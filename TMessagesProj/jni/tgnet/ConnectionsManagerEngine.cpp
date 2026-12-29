/*
 * This is the source code of tgnet library v. 1.1
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 */

// ConnectionsManager in engine mode: the Rust MTProto engine (jni/mtproto-engine, EngineHost.h) carries every
// session. tgnet keeps what sits above a session: the request queue and its admission (datacenter choice,
// authorization export, the per-type caps, the download byte budget), the datacenter table and its permanent keys
// in tgnet.dat, and the error policy of processRequestResult, which both backends share. The engine owns message
// ids, containers, acknowledgements, salts, pings, reconnection, temporary keys (PFS) and initConnection.

#include <algorithm>
#include <cinttypes>
#include <cmath>
#include <deque>
#include <numeric>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include "ConnectionsManager.h"
#include "EngineHost.h"
#include "Datacenter.h"
#include "Connection.h"
#include "Request.h"
#include "ByteArray.h"
#include "BuffersStorage.h"
#include "NativeByteBuffer.h"
#include "MTProtoScheme.h"
#include "ApiScheme.h"
#include "FileLog.h"
#include "DownloadRequestBudget.h"
#include "Timer.h"
#include "Config.h"


// The connection type of a datacenter's permanent-key maker in EngineState::sessions (no real type is all ones).
static const uint32_t ENGINE_KEY_MAKER_TYPE = 0xffffffff;
// Temporary keys of engine sessions live a day, as tgnet's own (Handshake, HandshakeTypeTemp).
static const int32_t ENGINE_TEMP_KEY_LIFETIME = 24 * 60 * 60;
static const uint32_t ENGINE_UPDATES_TOO_LONG = 0xe317af7e;
// A shared temporary key is given to a new session only with this much of its life left (seconds).
static const int32_t ENGINE_TEMP_KEY_MIN_LEFT = 5 * 60;
// How long a new worker session waits for a sibling of its address class that is making the class's temporary key
// (ms) before it makes one of its own.
static const int64_t ENGINE_TEMP_KEY_WAIT = 10000;

static inline uint64_t engineKeyClass(uint32_t datacenterId, bool media) {
    return ((uint64_t) datacenterId << 1) | (media ? 1 : 0);
}

// The class whose temporary key this session was making no longer waits for it (the session went or failed).
static void engineDropPendingKey(EngineState *engine, uint64_t handle) {
    for (auto iter = engine->temporaryKeysPending.begin(); iter != engine->temporaryKeysPending.end(); iter++) {
        if (iter->second.second == handle) {
            engine->temporaryKeysPending.erase(iter);
            return;
        }
    }
}

static int64_t engineKeyId(const uint8_t *key) {
    uint8_t hash[SHA_DIGEST_LENGTH];
    SHA1(key, 256, hash);
    int64_t id;
    memcpy(&id, hash + 12, sizeof(id));
    return id;
}

static const char *const ENGINE_PRODUCTION_KEY = "-----BEGIN RSA PUBLIC KEY-----\n"
                                                 "MIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g\n"
                                                 "5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO\n"
                                                 "62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/\n"
                                                 "+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9\n"
                                                 "t6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs\n"
                                                 "5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB\n"
                                                 "-----END RSA PUBLIC KEY-----";
static const char *const ENGINE_TEST_KEY = "-----BEGIN RSA PUBLIC KEY-----\n"
                                           "MIIBCgKCAQEAyMEdY1aR+sCR3ZSJrtztKTKqigvO/vBfqACJLZtS7QMgCGXJ6XIR\n"
                                           "yy7mx66W0/sOFa7/1mAZtEoIokDP3ShoqF4fVNb6XeqgQfaUHd8wJpDWHcR2OFwv\n"
                                           "plUUI1PLTktZ9uW2WE23b+ixNwJjJGwBDJPQEQFBE+vfmH0JP503wr5INS1poWg/\n"
                                           "j25sIWeYPHYeOrFp/eXaqhISP6G+q2IeTaWTXpwZj4LzXq5YOpk4bYEQ6mvRq7D1\n"
                                           "aHWfYmlEGepfaYR8Q0YqvvhYtMte3ITnuSJs171+GDqpdKcSwHnd6FudwGO4pcCO\n"
                                           "j4WcDuXc2CTHgH8gFTNhp/Y8/SpDOhvn9QIDAQAB\n"
                                           "-----END RSA PUBLIC KEY-----";

static inline uint64_t engineSessionKey(uint32_t datacenterId, uint32_t connectionType) {
    return ((uint64_t) datacenterId << 32) | connectionType;
}

static inline MTString engineString(const std::string &value) {
    return MTString{value.data(), value.size()};
}

static inline uint32_t engineDownloadSize(Request *request) {
    auto apiRequest = dynamic_cast<TL_api_request *>(request->rawRequest);
    return apiRequest != nullptr ? apiRequest->downloadSize : 0;
}

// Errors the engine makes for a request it gave up on locally (mtproto-core rpc::is_local_terminal_error): no
// retry helps, the caller gets them as they are.
static bool isEngineTerminalError(const std::string &text) {
    return text.rfind("RESPONSE_UNPACK_FAILED", 0) == 0 || text.rfind("PROTOCOL_ERROR", 0) == 0;
}

// help.getNearestDc: the smallest question that gets an answer.
static const uint32_t ENGINE_SMALLEST_QUESTION = 0x1fb33026;
// So long a main connection that is used up may be idle before what is asked next goes over another one (engineIsUsedUp)
static const int64_t ENGINE_USED_UP_IDLE = 2500;

// Everything a session setup points into, alive until mt_session_create returns.
struct EngineSetupStorage {
    std::deque<std::string> strings;
    std::vector<MTAddress> addresses;
    std::vector<MTString> publicKeys;
    MTEnvironment environment{};
    NativeByteBuffer *params = nullptr;
    std::vector<std::string> environmentStrings;

    ~EngineSetupStorage() {
        if (params != nullptr) {
            params->reuse();
        }
    }

    MTString keep(const std::string &value) {
        strings.push_back(value);
        return engineString(strings.back());
    }
};

void ConnectionsManager::setRustEngineRequested(bool value) {
    rustEngineRequested = value;
}

bool ConnectionsManager::isEngineMode() {
    return engineMode;
}

void ConnectionsManager::initEngine() {
    if (!rustEngineRequested || engineMode) {
        return;
    }
    if (EngineHost::getInstance() == nullptr) {
        if (LOGS_ENABLED) DEBUG_E("account%d: mtproto-engine unavailable, tgnet sessions stay", instanceNum);
        return;
    }
    engineMode = true;
    engine = new EngineState();
    engineLoadTemporaryKeys();
    if (LOGS_ENABLED) DEBUG_D("account%d: sessions run on the Rust MTProto engine", instanceNum);
}

void ConnectionsManager::engineCollectAddresses(Datacenter *datacenter, bool media, uint32_t connectionType, EngineSetupStorage &storage) {
    uint8_t strategy = getIpStratagy();
    std::vector<TcpAddress> *lists[2] = {nullptr, nullptr};
    // Temp addresses (applyDnsConfig's backup ones) for the Temp connection, and for the key exchange while the
    // datacenter has no permanent key (Datacenter::getCurrentAddress).
    if (((connectionType & 0x0000ffff) == ConnectionTypeTemp || !datacenter->hasPermanentAuthKey()) && !datacenter->addressesIpv4Temp.empty()) {
        lists[0] = &datacenter->addressesIpv4Temp;
    } else {
        std::vector<TcpAddress> *ipv4 = media ? &datacenter->addressesIpv4Download : &datacenter->addressesIpv4;
        std::vector<TcpAddress> *ipv6 = media ? &datacenter->addressesIpv6Download : &datacenter->addressesIpv6;
        // Both families, the preferred one first: tgnet's Connection leaves a strategy that keeps failing for
        // USE_IPV4_IPV6_RANDOM, the engine walks on to the other family.
        if (strategy == USE_IPV6_ONLY) {
            lists[0] = ipv6;
            lists[1] = ipv4;
        } else {
            lists[0] = ipv4;
            lists[1] = ipv6;
        }
    }
    // tgnet's Connection tries each address on its own port, 443 and 5222 (Datacenter::defaultPorts), and the static
    // addresses first through a proxy (Connection::connect, TcpAddressFlagStatic). The engine walks the list in order,
    // so it gets the same candidates.
    bool viaProxy = !proxyAddress.empty();
    auto add = [&](TcpAddress &address, int32_t port) {
        for (auto &added : storage.addresses) {
            if (added.port == port && address.address.size() == added.host.length && memcmp(address.address.data(), added.host.data, added.host.length) == 0) {
                return;
            }
        }
        MTAddress value{};
        value.host = storage.keep(address.address);
        value.port = (uint16_t) port;
        if (!address.secret.empty()) {
            MTString secret = storage.keep(address.secret);
            value.secret = MTBytes{(const uint8_t *) secret.data, secret.length};
        }
        storage.addresses.push_back(value);
    };
    // Within a family the static addresses go first through a proxy and last otherwise; each address on its own port
    // first, then on 443 and 5222. The two families alternate, the preferred one (tgnet's strategy) first: the engine
    // races the next address when the first has not connected in a second, so that one is of the other family, and a
    // family the network cannot reach (an IPv6 strategy without an IPv6 route) costs a second, not a connect timeout.
    std::vector<std::pair<TcpAddress *, int32_t>> candidates[2];
    for (int family = 0; family < 2; family++) {
        std::vector<TcpAddress> *list = lists[family];
        if (list == nullptr) {
            continue;
        }
        for (int pass = 0; pass < 2; pass++) {
            bool staticPass = viaProxy ? pass == 0 : pass == 1;
            for (auto &address : *list) {
                if (((address.flags & TcpAddressFlagStatic) != 0) == staticPass) {
                    candidates[family].emplace_back(&address, address.port);
                }
            }
        }
        for (int pass = 0; pass < 2; pass++) {
            bool staticPass = viaProxy ? pass == 0 : pass == 1;
            for (auto &address : *list) {
                if (((address.flags & TcpAddressFlagStatic) != 0) == staticPass && address.secret.empty()) {
                    candidates[family].emplace_back(&address, 443);
                    candidates[family].emplace_back(&address, 5222);
                }
            }
        }
    }
    for (size_t index = 0; index < std::max(candidates[0].size(), candidates[1].size()); index++) {
        for (auto &family : candidates) {
            if (index < family.size()) {
                add(*family[index].first, family[index].second);
            }
        }
    }
    auto working = engine->workingAddresses.find(engineKeyClass(datacenter->getDatacenterId(), media));
    if (working != engine->workingAddresses.end()) {
        for (size_t index = 1; index < storage.addresses.size(); index++) {
            MTAddress &address = storage.addresses[index];
            if (std::string(address.host.data, address.host.length) + ":" + std::to_string(address.port) == working->second) {
                std::rotate(storage.addresses.begin(), storage.addresses.begin() + index, storage.addresses.begin() + index + 1);
                break;
            }
        }
    }
    if (LOGS_ENABLED) {
        std::string text;
        for (auto &address : storage.addresses) {
            text += std::string(address.host.data, address.host.length) + ":" + std::to_string(address.port) + (address.secret.length != 0 ? "(s) " : " ");
        }
        DEBUG_D("account%d: engine addresses dc%u%s: %s", instanceNum, datacenter->getDatacenterId(), media ? " media" : "", text.c_str());
    }
}

static void engineFillProxy(MTProxy &proxy, const std::string &address, uint16_t port, const std::string &username, const std::string &password, const std::string &secret, EngineSetupStorage &storage) {
    proxy = MTProxy{};
    if (address.empty()) {
        proxy.kind = MTProxyKindNone;
        return;
    }
    proxy.host = storage.keep(address);
    proxy.port = port;
    if (!secret.empty()) {
        proxy.kind = MTProxyKindMTProxy;
        MTString bytes = storage.keep(secret);
        proxy.secret = MTBytes{(const uint8_t *) bytes.data, bytes.length};
    } else {
        proxy.kind = MTProxyKindSocks5;
        proxy.username = storage.keep(username);
        proxy.password = storage.keep(password);
    }
}

// Where the engine connects to: the address found for the proxy's name, if there is one. Towards the server the proxy keeps its name
// (engineFillEnvironment): that is what its owner has registered.
const std::string &ConnectionsManager::engineProxyHost() {
    return !namedProxyAddress.empty() && namedProxyHost == proxyAddress ? namedProxyAddress : proxyAddress;
}

void ConnectionsManager::engineFillEnvironment(MTEnvironment &environment, std::vector<std::string> &strings, NativeByteBuffer **params, bool cdn) {
    strings.clear();
    strings.reserve(12);
    environment = MTEnvironment{};
    environment.layer = currentLayer;
    environment.api_id = currentApiId;
    strings.push_back(cdn || currentDeviceModel.empty() ? "n/a" : currentDeviceModel);
    environment.device_model = engineString(strings.back());
    strings.push_back(cdn || currentSystemVersion.empty() ? "n/a" : currentSystemVersion);
    environment.system_version = engineString(strings.back());
    strings.push_back(currentAppVersion.empty() ? "n/a" : currentAppVersion);
    environment.app_version = engineString(strings.back());
    strings.push_back(currentSystemLangCode);
    environment.system_lang_code = engineString(strings.back());
    strings.push_back("android");
    environment.lang_pack = engineString(strings.back());
    strings.push_back(currentLangCode.empty() ? "en" : currentLangCode);
    environment.lang_code = engineString(strings.back());
    if (!proxyAddress.empty() && !proxySecret.empty()) {
        environment.has_proxy = 1;
        strings.push_back(proxyAddress);
        environment.proxy_address = engineString(strings.back());
        environment.proxy_port = proxyPort;
    }
    std::unique_ptr<JSONValue> json(createInitParams());
    NativeByteBuffer *buffer = BuffersStorage::getInstance().getFreeBuffer(json->getObjectSize());
    json->serializeToStream(buffer);
    environment.has_params = 1;
    environment.params = MTBytes{buffer->bytes(), buffer->position()};
    *params = buffer;
    // What initConnection carries, so the engine sends it again when any of it changes.
    std::string hash = std::to_string(currentVersion) + "|" + std::to_string(currentLayer) + "|" + currentLangCode + "|" + currentSystemLangCode + "|" +
                       currentRegId + "|" + proxyAddress + ":" + std::to_string(proxyPort) + "|" + std::to_string(currentDeviceTimezone) + "|" +
                       std::to_string(currentPerformanceClass) + "|" + (cdn ? "cdn" : "");
    uint8_t digest[SHA256_DIGEST_LENGTH];
    SHA256((const uint8_t *) hash.data(), hash.size(), digest);
    char hex[17];
    for (int a = 0; a < 8; a++) {
        snprintf(hex + a * 2, 3, "%02x", digest[a]);
    }
    strings.push_back(std::string(hex, 16));
    environment.init_hash = engineString(strings.back());
}

EngineSession *ConnectionsManager::getEngineSession(Datacenter *datacenter, uint32_t connectionType) {
    uint32_t baseType = connectionType & 0x0000ffff;
    if (baseType == ConnectionTypePush || baseType == ConnectionTypeProxy || datacenter == nullptr || !datacenter->hasPermanentAuthKey()) {
        return nullptr;
    }
    uint32_t datacenterId = datacenter->getDatacenterId();
    bool main = connectionType == ConnectionTypeGeneric && datacenterId == currentDatacenterId && movingToDatacenterId == DEFAULT_DATACENTER_ID;
    uint64_t key = engineSessionKey(datacenterId, connectionType);
    auto iter = engine->sessions.find(key);
    if (iter != engine->sessions.end()) {
        EngineSession &session = iter->second;
        if (session.main == main && session.permanentKeyId == datacenter->getPermanentAuthKeyId()) {
            return &session;
        }
        // The home datacenter moved, or the permanent key changed: a session of the old role or key goes, and its
        // requests are sent again on the new one.
        if (LOGS_ENABLED) DEBUG_D("account%d: engine session dc%u type 0x%x recreated (main %d -> %d)", instanceNum, datacenterId, connectionType, session.main, main);
        uint64_t handle = session.handle;
        for (auto &request : runningRequests) {
            if (request->engineSession == handle) {
                engine->requests.erase(request->engineRequestId);
                engine->retryingChained.erase(std::remove(engine->retryingChained.begin(), engine->retryingChained.end(), request->engineRequestId), engine->retryingChained.end());
                request->engineRequestId = 0;
                request->engineSession = 0;
                request->awaitingCaptchaCheck = false;
            }
        }
        engine->keysByHandle.erase(handle);
        engine->sessions.erase(iter);
        EngineHost::getInstance()->destroySession(handle);
    }

    bool cdn = datacenter->isCdnDatacenter;
    bool media = Connection::isMediaConnectionType((ConnectionType) baseType) && datacenter->hasMediaAddress();
    EngineSetupStorage storage;
    engineCollectAddresses(datacenter, media, connectionType, storage);
    if (storage.addresses.empty()) {
        if (LOGS_ENABLED) DEBUG_E("account%d: dc%u has no addresses for an engine session", instanceNum, datacenterId);
        return nullptr;
    }
    MTSessionSetup setup{};
    setup.datacenter_id = (int32_t) datacenterId;
    int16_t obfuscationId = (int16_t) (datacenterId + (testBackend ? 10000 : 0));
    setup.obfuscation_dc_id = media ? (int16_t) -obfuscationId : obfuscationId;
    setup.role = cdn ? MTSessionRoleCdn : (main ? MTSessionRoleMain : MTSessionRoleWorker);
    setup.framing = MTFramingAbridged;
    setup.addresses = storage.addresses.data();
    setup.address_count = storage.addresses.size();
    engineFillProxy(setup.proxy, engineProxyHost(), proxyPort, proxyUser, proxyPassword, proxySecret, storage);
    ByteArray *authKey = datacenter->authKeyPerm;
    // A permanent key made a moment ago goes in after the session is made: only then does the engine give it its
    // immunity (session_pfs.rs PFS_PERMANENT_KEY_IMMUNITY, 60 s), in which refused binds are retried, not reported as
    // PermanentKeyInvalid (which logs the account out on the home datacenter) while the server takes the new key in.
    auto madeAt = engine->permanentKeysMadeAt.find(datacenterId);
    bool youngKey = madeAt != engine->permanentKeysMadeAt.end() && getCurrentTimeMonotonicMillis() - madeAt->second < 60000;
    if (!youngKey) {
        setup.auth_key = MTBytes{authKey->bytes, authKey->length};
    }
    storage.publicKeys.push_back(storage.keep(testBackend ? ENGINE_TEST_KEY : ENGINE_PRODUCTION_KEY));
    setup.public_keys_pem = storage.publicKeys.data();
    setup.public_key_count = storage.publicKeys.size();
    MTTemporaryKey temporaryKey{};
    uint64_t pendingKeyClass = UINT64_MAX;
    if (!cdn) {
        setup.pfs_lifetime = ENGINE_TEMP_KEY_LIFETIME;
        setup.pfs_make_permanent_key = 0;
        uint64_t keyClass = engineKeyClass(datacenterId, media);
        auto shared = engine->temporaryKeys.find(keyClass);
        if (shared != engine->temporaryKeys.end() && (shared->second.boundTo != datacenter->getPermanentAuthKeyId() || shared->second.expiresAt < getCurrentTime() + ENGINE_TEMP_KEY_MIN_LEFT)) {
            engine->temporaryKeys.erase(shared);
            shared = engine->temporaryKeys.end();
            engineSaveTemporaryKeys();
        }
        if (shared != engine->temporaryKeys.end()) {
            EngineTemporaryKey &key = shared->second;
            temporaryKey.key = MTBytes{key.key.data(), key.key.size()};
            temporaryKey.expires_at = key.expiresAt;
            temporaryKey.bound_to = key.boundTo;
            temporaryKey.salts = key.salts.empty() ? nullptr : key.salts.data();
            temporaryKey.salt_count = key.salts.size();
            setup.pfs_temporary_key = &temporaryKey;
        } else {
            int64_t now = getCurrentTimeMonotonicMillis();
            auto pending = engine->temporaryKeysPending.find(keyClass);
            if (!main && pending != engine->temporaryKeysPending.end() && now - pending->second.first < ENGINE_TEMP_KEY_WAIT) {
                // A sibling binds the class's key in a moment: this session starts under it instead of a key
                // exchange of its own (engineShareTemporaryKey wakes the queue).
                return nullptr;
            }
            pendingKeyClass = keyClass;
        }
    }
    engineFillEnvironment(storage.environment, storage.environmentStrings, &storage.params, cdn);
    setup.environment = &storage.environment;
    setup.time_difference = timeDifference;
    setup.online = (uint8_t) (engine->online && (!engine->sparing || (main && engineHurries()))); // engineTellOnline
    setup.paused = (uint8_t) engineSessionSleeps(main);
    setup.keep_connected = (uint8_t) main;
    setup.idle_disconnect_after = main ? 0 : 60;
    setup.request_timeout = 5;

    uint64_t handle = EngineHost::getInstance()->createSession(instanceNum, setup);
    if (handle == 0) {
        if (LOGS_ENABLED) DEBUG_E("account%d: engine refused a session for dc%u type 0x%x", instanceNum, datacenterId, connectionType);
        return nullptr;
    }
    if (youngKey) {
        mt_session_set_auth_key(EngineHost::getInstance()->engine(), handle, MTBytes{authKey->bytes, authKey->length}, nullptr, 0, 0, MTString{nullptr, 0});
    }
    if (pendingKeyClass != UINT64_MAX) {
        engine->temporaryKeysPending[pendingKeyClass] = std::make_pair(getCurrentTimeMonotonicMillis(), handle);
    }
    EngineSession session;
    session.handle = handle;
    session.datacenterId = datacenterId;
    session.connectionType = connectionType;
    session.main = main;
    session.media = media;
    session.aside = baseType == ConnectionTypeGeneric && connectionType != ConnectionTypeGeneric;
    session.online = setup.online != 0;
    session.paused = setup.paused != 0;
    session.permanentKeyId = datacenter->getPermanentAuthKeyId();
    engineRememberAddresses(session, storage);
    engine->keysByHandle[handle] = key;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine session %" PRIu64 " dc%u type 0x%x%s%s, %d addresses%s", instanceNum, handle, datacenterId, connectionType, main ? " main" : "", media ? " media" : "", (int32_t) storage.addresses.size(), setup.pfs_temporary_key != nullptr ? ", shared temporary key" : "");
    return &(engine->sessions[key] = session);
}

void ConnectionsManager::engineRememberAddresses(EngineSession &session, EngineSetupStorage &storage) {
    session.addresses.clear();
    for (auto &address : storage.addresses) {
        session.addresses.push_back(std::string(address.host.data, address.host.length) + ":" + std::to_string(address.port));
    }
}

void ConnectionsManager::engineMakeAuthKey(Datacenter *datacenter) {
    uint32_t datacenterId = datacenter->getDatacenterId();
    uint64_t key = engineSessionKey(datacenterId, ENGINE_KEY_MAKER_TYPE);
    if (engine->sessions.find(key) != engine->sessions.end() || datacenter->hasPermanentAuthKey()) {
        return;
    }
    std::string publicKey = testBackend ? ENGINE_TEST_KEY : ENGINE_PRODUCTION_KEY;
    if (datacenter->isCdnDatacenter) {
        // A CDN's key is exchanged with its own RSA key, from help.getCdnConfig (as tgnet's Handshake does).
        auto cdnKey = engine->cdnKeys.find((int32_t) datacenterId);
        if (cdnKey == engine->cdnKeys.end()) {
            int64_t now = getCurrentTimeMonotonicMillis();
            if (!engine->loadingCdnKeys && (engine->lastCdnKeysRequest == 0 || now - engine->lastCdnKeysRequest >= 60000)) {
                engine->loadingCdnKeys = true;
                engine->lastCdnKeysRequest = now;
                sendRequest(new TL_help_getCdnConfig(), [this](TLObject *response, TL_error *error, int32_t networkType, int64_t responseTime, int64_t msgId, int32_t dcId) {
                    engine->loadingCdnKeys = false;
                    auto config = dynamic_cast<TL_cdnConfig *>(response);
                    if (config == nullptr) {
                        if (LOGS_ENABLED) DEBUG_E("account%d: engine: no CDN config", instanceNum);
                        return;
                    }
                    for (auto &key : config->public_keys) {
                        engine->cdnKeys[key->dc_id] = key->public_key;
                    }
                    if (LOGS_ENABLED) DEBUG_D("account%d: engine: %d CDN keys", instanceNum, (int32_t) config->public_keys.size());
                    processRequestQueue(AllConnectionTypes, 0);
                }, nullptr, nullptr, RequestFlagEnableUnauthorized | RequestFlagWithoutLogin, DEFAULT_DATACENTER_ID, ConnectionTypeGeneric, true);
            }
            return;
        }
        publicKey = cdnKey->second;
    }
    EngineSetupStorage storage;
    engineCollectAddresses(datacenter, false, ConnectionTypeGeneric, storage);
    if (storage.addresses.empty()) {
        return;
    }
    MTSessionSetup setup{};
    setup.datacenter_id = (int32_t) datacenterId;
    setup.obfuscation_dc_id = (int16_t) (datacenterId + (testBackend ? 10000 : 0));
    setup.role = MTSessionRoleWorker;
    setup.framing = MTFramingAbridged;
    setup.addresses = storage.addresses.data();
    setup.address_count = storage.addresses.size();
    engineFillProxy(setup.proxy, engineProxyHost(), proxyPort, proxyUser, proxyPassword, proxySecret, storage);
    setup.generate_key = 1;
    storage.publicKeys.push_back(storage.keep(publicKey));
    setup.public_keys_pem = storage.publicKeys.data();
    setup.public_key_count = storage.publicKeys.size();
    setup.time_difference = timeDifference;
    setup.online = 1;
    setup.keep_connected = 1;
    setup.request_timeout = 5;
    uint64_t handle = EngineHost::getInstance()->createSession(instanceNum, setup);
    if (handle == 0) {
        return;
    }
    EngineSession session;
    session.handle = handle;
    session.datacenterId = datacenterId;
    session.connectionType = ENGINE_KEY_MAKER_TYPE;
    session.keyMaker = true;
    session.online = true;
    engineRememberAddresses(session, storage);
    engine->sessions[key] = session;
    engine->keysByHandle[handle] = key;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine makes the permanent key of dc%u (session %" PRIu64 ")", instanceNum, datacenterId, handle);
}

void ConnectionsManager::engineSendRequest(Request *request, EngineSession *session) {
    if (engine->paused) {
        // tgnet's sleep stops its timers, not its sockets: a request still goes out. The sessions wake and the sleep
        // timeout starts again, as resumeNetwork(partial) does.
        networkPaused = false;
        lastMonotonicPauseTime = lastPauseTime = getCurrentTimeMonotonicMillis();
        lastSystemPauseTime = getCurrentTime();
        engineSetPaused(false);
    }
    if (session->aside) {
        engineFreshConnection(*session);
    } else if (session->main && connectionState == ConnectionStateConnected && engineIsUsedUp(*session) && !engineWaitsFor(*session) && !session->paused &&
               engine->heldSession != session->handle && getCurrentTimeMonotonicMillis() - session->heardAt >= ENGINE_USED_UP_IDLE) {
        engineRenew(*session);
    }
    TLObject *body = request->rpcRequest.get();
    NativeByteBuffer *buffer = BuffersStorage::getInstance().getFreeBuffer(body->getObjectSize());
    body->serializeToStream(buffer);

    MTRequest value{};
    value.id = EngineHost::getInstance()->nextRequestId();
    value.body = MTBytes{buffer->bytes(), buffer->position()};
    if (request->requestFlags & RequestFlagNeedQuickAck) {
        value.flags |= MTRequestFlagQuickAck;
    }
    if (!session->main) {
        value.flags |= MTRequestFlagWithoutUpdates;
    }
    if (!proxyAddress.empty()) {
        value.flags |= MTRequestFlagProgress; // for engineAnswerCutOff
    }
    request->heldBack = false;
    value.expected_response_size = engineDownloadSize(request);
    bool invokeAfter = (request->requestFlags & RequestFlagInvokeAfter) != 0;
    if (invokeAfter) {
        // A chained request stays in the engine while tgnet's policy decides on its errors
        // (RetryDecisionRequired), so the requests chained after it keep waiting for it and stay in order.
        value.flags |= MTRequestFlagDelegateRetryDecisions;
    }
    if (invokeAfter && engine->lastInvokeAfterRequest != 0 && engine->lastInvokeAfterSession == session->handle &&
        engine->requests.find(engine->lastInvokeAfterRequest) != engine->requests.end()) {
        value.invoke_after = engine->lastInvokeAfterRequest;
    }
    mt_session_send(EngineHost::getInstance()->engine(), session->handle, &value);
    buffer->reuse();

    if (invokeAfter) {
        engine->lastInvokeAfterRequest = value.id;
        engine->lastInvokeAfterSession = session->handle;
    }
    int64_t currentTimeMillis = getCurrentTimeMonotonicMillis();
    request->engineRequestId = value.id;
    request->engineSession = session->handle;
    request->messageId = 0;
    request->startTime = (int32_t) (currentTimeMillis / 1000);
    request->startTimeMillis = currentTimeMillis;
    engine->requests[value.id] = request->requestToken;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine request %" PRIu64 " token %d - %s on session %" PRIu64 "%s", instanceNum, value.id, request->requestToken, typeid(*request->rawRequest).name(), session->handle, value.invoke_after != 0 ? " (after)" : "");

    uint32_t baseType = request->connectionType & 0x0000ffff;
    if (baseType == ConnectionTypeDownload || baseType == ConnectionTypeUpload) {
        request->onWriteToSocket();
    }
}

void ConnectionsManager::engineCancelRequest(Request *request) {
    if (request->engineRequestId == 0) {
        return;
    }
    mt_session_cancel(EngineHost::getInstance()->engine(), request->engineSession, request->engineRequestId);
    engine->requests.erase(request->engineRequestId);
    engine->retryingChained.erase(std::remove(engine->retryingChained.begin(), engine->retryingChained.end(), request->engineRequestId), engine->retryingChained.end());
    if (engine->lastInvokeAfterRequest == request->engineRequestId) {
        engine->lastInvokeAfterRequest = 0;
    }
    request->engineRequestId = 0;
    request->engineSession = 0;
}

void ConnectionsManager::engineDestroySessions(int32_t datacenterId) {
    for (auto iter = engine->sessions.begin(); iter != engine->sessions.end();) {
        EngineSession &session = iter->second;
        if (datacenterId != -1 && session.datacenterId != (uint32_t) datacenterId) {
            iter++;
            continue;
        }
        uint64_t handle = session.handle;
        for (auto &request : runningRequests) {
            if (request->engineSession == handle) {
                engine->requests.erase(request->engineRequestId);
                engine->retryingChained.erase(std::remove(engine->retryingChained.begin(), engine->retryingChained.end(), request->engineRequestId), engine->retryingChained.end());
                request->engineRequestId = 0;
                request->engineSession = 0;
                request->awaitingCaptchaCheck = false;
            }
        }
        engine->keysByHandle.erase(handle);
        engineDropPendingKey(engine, handle);
        EngineHost::getInstance()->destroySession(handle);
        iter = engine->sessions.erase(iter);
    }
    if (datacenterId == -1) {
        engine->lastInvokeAfterRequest = 0;
    }
}

void ConnectionsManager::engineDestroyMainSessions() {
    // The home datacenter changed: its Generic sessions get the new roles (one main, the old one a worker) when the
    // next request makes them, and requests in flight on them go again there.
    for (auto iter = engine->sessions.begin(); iter != engine->sessions.end();) {
        EngineSession &session = iter->second;
        bool generic = !session.keyMaker && (session.connectionType & 0x0000ffff) == ConnectionTypeGeneric;
        if (!session.main && !(generic && session.datacenterId == currentDatacenterId)) {
            iter++;
            continue;
        }
        uint64_t handle = session.handle;
        for (auto &request : runningRequests) {
            if (request->engineSession == handle) {
                engine->requests.erase(request->engineRequestId);
                engine->retryingChained.erase(std::remove(engine->retryingChained.begin(), engine->retryingChained.end(), request->engineRequestId), engine->retryingChained.end());
                request->engineRequestId = 0;
                request->engineSession = 0;
                request->awaitingCaptchaCheck = false;
            }
        }
        engine->keysByHandle.erase(handle);
        engineDropPendingKey(engine, handle);
        EngineHost::getInstance()->destroySession(handle);
        iter = engine->sessions.erase(iter);
    }
}

void ConnectionsManager::engineApplyAddresses(uint32_t datacenterId) {
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        if (datacenterId != DEFAULT_DATACENTER_ID && session.datacenterId != datacenterId) {
            continue;
        }
        Datacenter *datacenter = getDatacenterWithId(session.datacenterId);
        if (datacenter == nullptr) {
            continue;
        }
        EngineSetupStorage storage;
        uint32_t type = session.keyMaker ? ConnectionTypeGeneric : session.connectionType;
        engineCollectAddresses(datacenter, session.media, type, storage);
        if (!storage.addresses.empty()) {
            // The engine reconnects on any change of the list, its order included: only a changed set of addresses
            // goes to it, not the reordering engineCollectAddresses does by the working address.
            std::vector<std::string> kept = session.addresses;
            std::vector<std::string> previous = kept;
            engineRememberAddresses(session, storage);
            std::vector<std::string> current = session.addresses;
            std::sort(previous.begin(), previous.end());
            std::sort(current.begin(), current.end());
            if (previous == current) {
                session.addresses = std::move(kept);
                continue;
            }
            mt_session_set_addresses(EngineHost::getInstance()->engine(), session.handle, storage.addresses.data(), storage.addresses.size());
        }
    }
}

void ConnectionsManager::engineApplyProxy() {
    engineForgetSilences();
    for (auto &iter : engine->sessions) {
        EngineSetupStorage storage;
        MTProxy proxy;
        engineFillProxy(proxy, engineProxyHost(), proxyPort, proxyUser, proxyPassword, proxySecret, storage);
        iter.second.keySilences = 0; // another proxy: the engine begins anew as well
        iter.second.keyAgainAt = 0;
        mt_session_set_proxy(EngineHost::getInstance()->engine(), iter.second.handle, &proxy);
    }
    // Static addresses go first through a proxy (engineCollectAddresses); what worked without it says nothing now.
    engine->workingAddresses.clear();
    engineApplyAddresses(DEFAULT_DATACENTER_ID);
    engineApplyEnvironment();
}

void ConnectionsManager::engineApplyEnvironment() {
    if (LOGS_ENABLED) DEBUG_D("account%d: engine environment updated (lang %s, system %s)", instanceNum, currentLangCode.c_str(), currentSystemLangCode.c_str());
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        if (session.keyMaker) {
            continue;
        }
        Datacenter *datacenter = getDatacenterWithId(session.datacenterId);
        bool cdn = datacenter != nullptr && datacenter->isCdnDatacenter;
        EngineSetupStorage storage;
        engineFillEnvironment(storage.environment, storage.environmentStrings, &storage.params, cdn);
        // The no-op the engine sends with the new initConnection when the hash changed.
        auto noop = std::make_unique<TL_help_getConfig>();
        NativeByteBuffer *buffer = BuffersStorage::getInstance().getFreeBuffer(noop->getObjectSize());
        noop->serializeToStream(buffer);
        MTRequest request{};
        request.id = EngineHost::getInstance()->nextRequestId();
        request.body = MTBytes{buffer->bytes(), buffer->position()};
        request.flags = MTRequestFlagAutomaticFloodWait | MTRequestFlagRetryServerErrors | (session.main ? 0 : MTRequestFlagWithoutUpdates);
        mt_session_update_environment(EngineHost::getInstance()->engine(), session.handle, &storage.environment, &request);
        buffer->reuse();
    }
}

void ConnectionsManager::engineSetOnline(bool online) {
    if (engine->online == online) {
        return;
    }
    engine->online = online;
    engineTellOnline();
}

// Proxy Lists, round 22 (REVIEW R251): through some proxies no connection lasts. In Iran the filter lets some forty packets of the client pass, and
// then nothing. Two things then went on for ever, in Telegram without this change as well: nine connections a minute, a megabyte a minute.
//
// 1. An answer longer than what a connection carries never arrives, and the server sends it over every new connection again, before anything else
// (messages.getAvailableEffects has 195 KB, a language pack 222). So when connections end in the middle of one, the request is held back: after the
// second time if it is longer than what any of the last connections carried, after the third in any case (the contacts, 95 KB, had not arrived after 28
// connections of up to 105). For a minute, then for two, and so on up to ten, or until the proxy or the network is another one. While the list of chats
// is loading, one that is longer than what the connections carried on average makes way at once. Not what a screen waits for, or what the app has
// missed: that is asked for again after ten seconds, then twenty. A connection that had received next to nothing when it ended says nothing.
//
// Every start asks for eight long answers about stickers, reactions and effects, 54 to 190 KB. One after the other, each of them cost a connection or three, five
// to eight seconds each, before it was held back: two minutes, in which the chats came in between, and none of the eight. So these make way together (engineMakeWay).
//
// Two kinds are asked for again in another size instead: the pages of chats (ChatPages.java), and pieces of files. Those of a story, of a video that is
// being played or of a large file have 128 KB, and did not arrive at all. The app has a way to ask for 32 KB, for when a server refuses the size.
static const int32_t ENGINE_HOLD_BACK_MAX = 600;
static const size_t ENGINE_CONNECTIONS_REMEMBERED = 8;
static const int64_t ENGINE_NEXT_TO_NOTHING = 8 * 1024;
static const int32_t ENGINE_BROUGHT_NOTHING = 3;

static int64_t averageOf(const std::deque<int64_t> &carried) {
    return carried.empty() ? 0 : std::accumulate(carried.begin(), carried.end(), (int64_t) 0) / (int64_t) carried.size();
}

void ConnectionsManager::engineAnswerCutOff(EngineSession &session) {
    uint64_t id = session.arriving;
    int64_t received = session.received;
    int64_t began = session.since;
    session.arriving = 0;
    session.received = 0;
    session.since = getCurrentTimeMonotonicMillis();
    // For ChatPages.java: the connection that the pages of chats come over, the main one or the one beside it
    bool carriesPages = std::any_of(runningRequests.begin(), runningRequests.end(), [&session](const std::unique_ptr<Request> &request) {
        return request->engineRequestId != 0 && request->engineSession == session.handle && !request->cancelled && (request->requestFlags & RequestFlagNotHeldBack) != 0;
    });
    if (carriesPages && received > 0) {
        bool notHeldBack = id != 0 && std::any_of(runningRequests.begin(), runningRequests.end(), [id](const std::unique_ptr<Request> &request) {
            return request->engineRequestId == id && (request->requestFlags & RequestFlagNotHeldBack) != 0;
        });
        lastConnectionBytes = std::min<int64_t>(received, INT32_MAX) + (notHeldBack ? std::min<int64_t>(session.arrivingBytes, INT32_MAX) << 32 : 0);
    }
    if (session.main && received > 0) {
        if (session.brought) {
            session.broughtNothing = 0;
        } else if (received >= ENGINE_NEXT_TO_NOTHING && ++session.broughtNothing == ENGINE_BROUGHT_NOTHING && !proxyAddress.empty()) {
            scheduleTask([&] {
                engineBeginAnew();
            });
        }
    }
    session.brought = false;
    if (proxyAddress.empty()) {
        return;
    }
    auto cutOff = id == 0 ? runningRequests.end() : std::find_if(runningRequests.begin(), runningRequests.end(), [id](const std::unique_ptr<Request> &request) {
        return request->engineRequestId == id;
    });
    if (cutOff != runningRequests.end() && !engine->smallPieces && ((*cutOff)->requestFlags & RequestFlagInSmallerPieces) != 0 && ++(*cutOff)->answersCutOff == 2) {
        if (LOGS_ENABLED) DEBUG_D("account%d: engine pieces of files with %" PRId64 " KB do not arrive through this proxy: smaller ones", instanceNum, session.arrivingBytes / 1024);
        engine->smallPieces = true;
    }
    std::deque<int64_t> &carried = engine->carried;
    if (received >= ENGINE_NEXT_TO_NOTHING) {
        carried.push_back(received);
        if (carried.size() > ENGINE_CONNECTIONS_REMEMBERED) {
            carried.pop_front();
        }
    }
    if (!engine->sparing || carried.empty()) {
        return;
    }
    if (session.main) {
        engineMakeWay(session, began);
    }
    if (cutOff == runningRequests.end() || (*cutOff)->heldBack || session.aside) {
        return;
    }
    Request *request = cutOff->get();
    uint32_t baseType = request->connectionType & 0x0000ffff;
    if (request->cancelled || (request->requestFlags & (RequestFlagInvokeAfter | RequestFlagNotHeldBack)) != 0 || baseType == ConnectionTypeDownload || baseType == ConnectionTypeUpload) {
        return;
    }
    bool waitedFor = (request->requestFlags & RequestFlagWaitedFor) != 0 || guidsByRequests.find(request->requestToken) != guidsByRequests.end();
    bool makesWay = carriesPages && !waitedFor;
    int64_t average = averageOf(carried);
    int64_t most = *std::max_element(carried.begin(), carried.end());
    int32_t times = request->timesHeldBack > 0 || (!waitedFor && (request->requestFlags & RequestFlagMakesWay) != 0) ? 1 : session.arrivingBytes <= (makesWay ? average : most) ? 3 : makesWay ? 1 : 2;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine connection ended after %" PRId64 " KB, in the middle of %" PRId64 " KB (token %d); on average they carried %" PRId64 " KB, at most %" PRId64 "%s%s", instanceNum, received / 1024, session.arrivingBytes / 1024, request->requestToken, average / 1024, most / 1024, carriesPages ? "; chats are loading" : "", waitedFor ? "; waited for" : "");
    if (++request->answersCutOff < times) {
        return;
    }
    int32_t seconds = std::min(ENGINE_HOLD_BACK_MAX, (waitedFor ? 10 : 60) << std::min(request->timesHeldBack, 6));
    if (LOGS_ENABLED) DEBUG_D("account%d: engine answer of %" PRId64 " KB to %s (token %d) does not fit into a connection: held back for %d s", instanceNum, session.arrivingBytes / 1024, typeid(*request->rawRequest).name(), request->requestToken, seconds);
    engineHoldBack(request, seconds);
}

void ConnectionsManager::engineHoldBack(Request *request, int32_t seconds) {
    engineCancelRequest(request);
    request->answersCutOff = 0;
    request->timesHeldBack++;
    request->heldBack = true;
    request->minStartTime = (int32_t) (getCurrentTimeMonotonicMillis() / 1000) + seconds;
}

// Those that have been waiting since before the connection that has just ended: they had their time. A small one that was asked for a moment ago is let through.
void ConnectionsManager::engineMakeWay(EngineSession &session, int64_t began) {
    int32_t count = 0;
    for (auto &iter : runningRequests) {
        Request *request = iter.get();
        if (request->engineRequestId == 0 || request->engineSession != session.handle || request->cancelled || (request->requestFlags & RequestFlagMakesWay) == 0 ||
            request->startTimeMillis >= began || guidsByRequests.find(request->requestToken) != guidsByRequests.end()) {
            continue;
        }
        engineHoldBack(request, std::min(ENGINE_HOLD_BACK_MAX, 60 << std::min(request->timesHeldBack, 6)));
        count++;
    }
    if (LOGS_ENABLED && count > 0) DEBUG_D("account%d: engine %d answers about stickers make way", instanceNum, count);
}

// A large piece of a file ends as if the server had refused its size (FileLoadOperation.processRequestResult): the app asks for smaller ones.
bool ConnectionsManager::engineRefusePiece(Request *request) {
    if (!engine->smallPieces || (request->requestFlags & RequestFlagInSmallerPieces) == 0) {
        return false;
    }
    engineCancelRequest(request);
    TL_error error;
    error.code = 400;
    error.text = "LIMIT_INVALID";
    int32_t dcId = request->datacenterId != DEFAULT_DATACENTER_ID ? request->datacenterId : currentDatacenterId;
    request->onComplete(nullptr, &error, currentNetworkType, 0, 0, dcId);
    return true;
}

// 2. The engine asks an online main session's connection every two seconds whether it is alive: that alone uses it up within a minute. And with those
// questions go the receipts of what has come; what goes into the silence is lost, and the server sends the same again over the next connection, where it
// may leave no room for anything else. So after two silent ends in three minutes the sessions are offline ones to the engine. It asks those once a
// minute, and keeps the receipts for the first packet of the next connection. Then the main session is asked from here when it has heard nothing for
// 19 s, as tgnet does it. And while requests wait, a silence is noticed from here, sooner than the engine would (7 s), and it connects anew.
//
// Before that, the first two silences are the engine's to notice, and it waits the longer the longer its pings took: 4 s after pings of 0.3 s, 14 s after pings of
// 12.5 s (emulator run 52456573139), and 44 and 47 s right after a login, while 300 proxies were being checked (private run p66). On a line of 12 KB/s a ping took
// up to 49 s in such a minute (p73). tgnet gives its main connection 16 s at most while requests wait (Connection::currentTimeout), and one that has brought a good
// deal and then nothing gets no more here either. Not less: connections that were alive said nothing for 10 s on GPRS, and for 13 s on that line. One that has
// brought nothing yet is left to the engine: on GPRS the questions of a start alone need ten seconds to get out.
static const int64_t ENGINE_SILENCES_WITHIN = 180000;
static const size_t ENGINE_SILENCES = 2;
static const int64_t ENGINE_SIGN_OF_LIFE = 19000;
static const int64_t ENGINE_SILENT_FOR = 4000;
static const int64_t ENGINE_SILENT_AT_MOST = 16000;

// REVIEW R267: that is about a connection that is there. While the main session has none, it is an online one all the same: an attempt that nothing answers is given up
// after some 8 s then, and an offline session's after 40. A proxy that had been silent for three quarters of a minute worked again, and Telegram sat on such an attempt.
//
// But on a slow line that is full the first answer needs longer. On 12 kbit/s, while proxies were being checked, it came after 25 to 83 s: sixteen attempts in five minutes
// were given up after 11 to 20 s each, and there was no connection until the end (REVIEW R272, emulator run 52513893785). So not where the line has shown that it is slow.
//
// What shows it is how much a connection has brought in its first seconds. The last ping says little: it waits in the same queue as all that was asked with it, and was more than 4 s
// where a connection had brought 60 KB in two seconds, so that Telegram was patient with dead connections (private run p118). But where not even one of the last pings was short the
// line is slow, whatever it carries.
static const int32_t ENGINE_QUICK_LINE = 15000;
static const int32_t ENGINE_SHORT_PING = 2500;

// 1: quick, -1: slow, 0: no connection has had enough to bring yet
int32_t ConnectionsManager::engineLine() {
    if (engine->pings.size() > 1 && *std::min_element(engine->pings.begin(), engine->pings.end()) >= ENGINE_SHORT_PING) {
        return -1;
    }
    int32_t most = 0;
    for (int32_t speed : engine->speeds) {
        most = std::max(most, speed);
    }
    for (auto &iter : engine->sessions) {
        most = std::max(most, iter.second.speed);
    }
    return most == 0 ? 0 : most > ENGINE_QUICK_LINE ? 1 : -1;
}

void ConnectionsManager::engineNoteConnected(EngineSession &session) {
    session.heardAt = session.connectedAt = getCurrentTimeMonotonicMillis();
    if (session.speed != 0) {
        engine->speeds.push_back(session.speed);
        if (engine->speeds.size() > 4) {
            engine->speeds.pop_front();
        }
        session.speed = 0;
    }
}

bool ConnectionsManager::engineHurries() {
    return connectionState != ConnectionStateConnected && engineLine() >= 0;
}

void ConnectionsManager::engineTellOnline() {
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        bool online = engine->online && (!engine->sparing || session.keyMaker || (session.main && engineHurries()));
        if (session.online != online) {
            session.online = online;
            mt_session_set_online(EngineHost::getInstance()->engine(), session.handle, (uint8_t) online);
        }
    }
}

void ConnectionsManager::engineNoteSilence() {
    int64_t now = getCurrentTimeMonotonicMillis();
    std::vector<int64_t> &silences = engine->silences;
    silences.erase(std::remove_if(silences.begin(), silences.end(), [now](int64_t at) { return now - at > ENGINE_SILENCES_WITHIN; }), silences.end());
    silences.push_back(now);
    if (engine->sparing || silences.size() < ENGINE_SILENCES || proxyAddress.empty()) {
        engineSortRequests();
        return;
    }
    if (LOGS_ENABLED) DEBUG_D("account%d: engine connections through this proxy do not last: fewer pings", instanceNum);
    engine->sparing = true;
    engine->lastSignOfLife = now;
    engineTellOnline();
    engineSortRequests();
}

// REVIEW R273. A connection that carries 30 to 130 KB has to carry everything, and the updates of a big account alone may fill it. Of an account with 4,435 chats 106 were
// there after 200 s behind the filter in Iran (private run p116): each connection of the main session brought 10 to 60 updates and some small answers within a second or two,
// was silent then, and never brought a page of chats. Alone on a fresh connection the same 100 chats, 52 KB, came every time, within a second: 63 times, through five proxies, of
// which four let no connection last. So where connections do not last, such requests go beside the main session: over sessions of their own, which get no updates, and each over
// a connection that has carried nothing yet. The pages of chats over one of them, the pinned chats over the other. For that one silence is sign enough: the second one was noticed
// 14 s after the first, and until then nobody had seen a chat (private run p117).
//
// Where connections last nothing changes. And if a proxy does not let another connection through beside the main one, all goes over that again, for some minutes.
static const int32_t ENGINE_ASIDE_IN_VAIN = 3;
static const int64_t ENGINE_ASIDE_AGAIN = 180000;

uint32_t ConnectionsManager::engineConnectionType(Request *request) {
    if (proxyAddress.empty() || (request->requestFlags & RequestFlagAside) == 0 || request->connectionType != ConnectionTypeGeneric ||
        (request->datacenterId != DEFAULT_DATACENTER_ID && request->datacenterId != currentDatacenterId)) {
        return request->connectionType;
    }
    int64_t now = getCurrentTimeMonotonicMillis();
    bool silence = !engine->silences.empty() && now - engine->silences.back() < ENGINE_SILENCES_WITHIN;
    if ((!engine->sparing && !silence) || (engine->asideInVain >= ENGINE_ASIDE_IN_VAIN && now - engine->asideInVainAt < ENGINE_ASIDE_AGAIN)) {
        return request->connectionType;
    }
    return ConnectionTypeGeneric | (((request->requestFlags & RequestFlagNotHeldBack) != 0 ? 1u : 2u) << 16);
}

bool ConnectionsManager::engineWaitsFor(EngineSession &session) {
    return std::any_of(runningRequests.begin(), runningRequests.end(), [&session](const std::unique_ptr<Request> &request) {
        return request->engineRequestId != 0 && request->engineSession == session.handle && !request->cancelled;
    });
}

// Before something is asked beside the main session: over a connection that nothing has been asked over, unless others wait for their answers there.
void ConnectionsManager::engineFreshConnection(EngineSession &session) {
    if (session.used && session.connected && !engineWaitsFor(session) && !session.paused && engine->heldSession != session.handle) {
        engineRenew(session);
    }
    session.used = true;
}

// Another connection for a session on whose last one nothing waits.
void ConnectionsManager::engineRenew(EngineSession &session) {
    mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, 1);
    mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, 0);
    session.connected = false;
    session.brought = false;
    session.received = 0;
    session.arriving = 0;
    session.waitsSince = 0;
    session.since = getCurrentTimeMonotonicMillis();
}

// What waits and goes another way from now on is asked for again there.
void ConnectionsManager::engineSortRequests() {
    bool moved = false;
    for (auto &request : runningRequests) {
        if (request->engineRequestId == 0 || request->cancelled || (request->requestFlags & RequestFlagAside) == 0) {
            continue;
        }
        auto key = engine->keysByHandle.find(request->engineSession);
        if (key != engine->keysByHandle.end() && key->second != engineSessionKey(currentDatacenterId, engineConnectionType(request.get()))) {
            engineCancelRequest(request.get());
            moved = true;
        }
    }
    if (moved) {
        scheduleTask([&] {
            processRequestQueue(0, 0);
        });
    }
}

// A connection beside the main one has ended and had brought next to nothing of what waits, though the main one has heard from the server a moment ago.
void ConnectionsManager::engineNoteAsideInVain(EngineSession &session) {
    int64_t now = getCurrentTimeMonotonicMillis();
    if (session.received >= ENGINE_NEXT_TO_NOTHING || now - engine->lastSignOfLife > 10000 || !engineWaitsFor(session)) {
        return;
    }
    if (engine->asideInVain >= ENGINE_ASIDE_IN_VAIN) {
        engine->asideInVain = 0; // those three were minutes ago
    }
    engine->asideInVainAt = now;
    if (++engine->asideInVain == ENGINE_ASIDE_IN_VAIN) {
        if (LOGS_ENABLED) DEBUG_D("account%d: engine nothing comes beside the main connection: all over that one again", instanceNum);
        scheduleTask([&] {
            engineSortRequests();
        });
    }
}

// Another proxy, or another network: nothing learned about the last one holds.
void ConnectionsManager::engineForgetSilences() {
    engine->silences.clear();
    engine->carried.clear();
    engine->sparing = false;
    engine->smallPieces = false;
    engine->pings.clear();
    engine->speeds.clear();
    for (auto &iter : engine->sessions) {
        iter.second.speed = 0;
    }
    engine->asideInVain = 0;
    engineTellOnline();
    for (auto &request : runningRequests) {
        request->answersCutOff = 0;
        request->timesHeldBack = 0;
        if (request->heldBack) {
            request->heldBack = false;
            request->minStartTime = 0;
        }
    }
}

// REVIEW R265: every key exchange that fails makes the engine wait twice as long for the next one, up to a minute, as a server may refuse them all. One that got no answer
// was refused by nobody. A proxy behind a filter, or on a congested line, may answer again at any moment, and whoever has just logged in, or whose temporary key has
// expired, has no connection until then (private runs: the first answer of one came after 22 s; beside the same proxy the pauses grew to 48 s, three minutes in all). So
// while the app is in front of the user, the next exchange through a proxy waits no longer than this. A paused session that goes on forgets its failures.
static const int32_t ENGINE_KEY_PAUSE_MOST = 4; // s

void ConnectionsManager::engineNoteKeySilence(EngineSession &session) {
    int32_t pause = 1 << std::min(session.keySilences++, 6); // the engine's, in seconds
    session.keyAgainAt = !proxyAddress.empty() && pause > ENGINE_KEY_PAUSE_MOST ? getCurrentTimeMonotonicMillis() + ENGINE_KEY_PAUSE_MOST * 1000 : 0;
}

void ConnectionsManager::engineMakeKeysAgain(int64_t now) {
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        if (session.keyAgainAt == 0 || now < session.keyAgainAt) {
            continue;
        }
        session.keyAgainAt = 0;
        session.keySilences = 0;
        if (engine->paused || session.paused || !networkAvailable) {
            continue; // it begins anew when it wakes
        }
        if (LOGS_ENABLED) DEBUG_D("account%d: engine key exchange with dc%u: silence is no refusal, now again", instanceNum, session.datacenterId);
        mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, 1);
        mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, 0);
    }
}

// REVIEW R274. Behind such a filter a connection has brought all that it ever will after a second or two. What was asked over the main one waited until the silence was noticed, and
// then for the next one: 5.6 s in the middle, more than 9 for one in four, a message that is being sent as well (private run p117). But by then it is known what connections carry
// there. One that has brought at least half of that, not many times as much, and is silent now, is at its end: 3 s show it, and if nothing waits on it, what is asked next goes over
// another one at once. Not on a slow line, where a live one may be silent for longer. (The titles do not show a change that takes a moment: ConnectionsManager.getShownConnectionState.)
static const int64_t ENGINE_USED_UP_SILENT = 3000;
// And a main connection that has brought far more than any that fell silent shows that they last again: what was learned in some bad minutes is over.
static const int64_t ENGINE_LASTS_AGAIN = 256 * 1024;

bool ConnectionsManager::engineIsUsedUp(EngineSession &session) {
    std::deque<int64_t> &carried = engine->carried;
    return engine->sparing && !carried.empty() && session.received >= averageOf(carried) / 2 && session.received <= *std::max_element(carried.begin(), carried.end()) * 3 &&
           engineLine() > 0;
}

void ConnectionsManager::engineSpare(int64_t now) {
    if (engine->sparing && !engine->carried.empty()) {
        int64_t most = std::max(ENGINE_LASTS_AGAIN, *std::max_element(engine->carried.begin(), engine->carried.end()) * 3);
        if (std::any_of(engine->sessions.begin(), engine->sessions.end(), [most](const auto &iter) { return iter.second.main && iter.second.received > most; })) {
            if (LOGS_ENABLED) DEBUG_D("account%d: engine connections through this proxy last again", instanceNum);
            engineForgetSilences();
        }
    }
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        if (session.main) {
            // Connected, or on a connection that has brought a good deal, but no whole answer yet: the engine would wait longer after each of those.
            bool brings = engine->mainStateFlags != -1 && (engine->mainStateFlags & MTConnectionStateConnected) != 0 && session.received >= ENGINE_NEXT_TO_NOTHING;
            engineWatch(session, connectionState == ConnectionStateConnected || brings, now);
        } else if (session.aside) {
            engineWatch(session, session.connected, now);
        }
    }
}

void ConnectionsManager::engineWatch(EngineSession &session, bool connected, int64_t now) {
    if (!engine->online || engine->paused || session.paused || !connected) {
        // Counted anew when it is there again. The word that the user is gone is on its way when the app is left: when the user came back, minutes later, that would
        // have been a silence of minutes, and the end of a connection that was alive.
        session.waitsSince = 0;
        return;
    }
    MTEngine *mtEngine = EngineHost::getInstance()->engine();
    bool waits = std::any_of(runningRequests.begin(), runningRequests.end(), [&session](const std::unique_ptr<Request> &request) {
        return request->engineRequestId != 0 && request->engineSession == session.handle;
    });
    session.waitsSince = !waits ? 0 : session.waitsSince == 0 ? now : session.waitsSince;
    if (waits) {
        // As long as the engine gives an online session on a link with this ping. Longer if new connections bring next to nothing either: the server may be slow.
        int64_t ping = engineLine() > 0 ? std::min(currentPingTimeLive, 1500) : currentPingTimeLive;
        int64_t silentFor = !engine->sparing ? ENGINE_SILENT_AT_MOST : std::min(ENGINE_SILENT_AT_MOST, std::max(ENGINE_SILENT_FOR, ping * 15 / 4 + 1500));
        if (engineIsUsedUp(session)) {
            silentFor = ENGINE_USED_UP_SILENT;
        }
        silentFor <<= std::min(session.connectedInVain, 2);
        bool judged = engine->sparing || session.received >= ENGINE_NEXT_TO_NOTHING;
        if (judged && now - std::max(session.heardAt, session.waitsSince) >= silentFor) {
            if (LOGS_ENABLED) DEBUG_D("account%d: engine connection is silent for %" PRId64 " ms, and requests wait: a new one", instanceNum, now - std::max(session.heardAt, session.waitsSince));
            session.heardAt = now;
            session.connectedInVain = session.received < ENGINE_NEXT_TO_NOTHING ? session.connectedInVain + 1 : 0;
            mt_session_set_paused(mtEngine, session.handle, 1); // closes it, and sends nothing
            session.connected = false;
            engineNoteSilence();
            if (session.aside) {
                engineNoteAsideInVain(session);
            }
            engineAnswerCutOff(session);
            if (!engineHoldForPages(session)) {
                mt_session_set_paused(mtEngine, session.handle, 0);
            }
        }
    } else if (session.main && engine->sparing && now - engine->lastSignOfLife >= ENGINE_SIGN_OF_LIFE) {
        engine->lastSignOfLife = now;
        MTRequest value{};
        value.id = EngineHost::getInstance()->nextRequestId();
        value.body = MTBytes{(const uint8_t *) &ENGINE_SMALLEST_QUESTION, sizeof(ENGINE_SMALLEST_QUESTION)};
        mt_session_send(mtEngine, session.handle, &value);
    }
}

// The main connection has ended while a page of chats was on its way, and ChatPages.java decides whether it is asked for again, smaller. That the last one is
// not wanted any more has to be in the first packet of the next connection: a moment later the server has sent that page already, the connection is silent, and
// the engine does not say it twice. Where a connection carries 16 KB nothing else ever came then (emulator run 52385465883). So the next one waits until it is
// decided, a tenth of a second. Not after a connection that had brought next to nothing: there the engine's own delays are right.
static const int64_t ENGINE_DECIDED_FOR = 30;
static const int64_t ENGINE_HELD_AT_MOST = 1000;

bool ConnectionsManager::engineHoldForPages(EngineSession &session) {
    if (engine->heldSession != 0 || engine->paused || session.paused || (lastConnectionBytes & 0xffffffffLL) < ENGINE_NEXT_TO_NOTHING ||
        std::none_of(runningRequests.begin(), runningRequests.end(), [&session](const std::unique_ptr<Request> &request) {
            return request->engineRequestId != 0 && request->engineSession == session.handle && !request->cancelled && (request->requestFlags & RequestFlagNotHeldBack) != 0;
        })) {
        return engine->heldSession == session.handle;
    }
    engine->heldSession = session.handle;
    engine->heldSince = getCurrentTimeMonotonicMillis();
    engine->decidedAt = 0;
    mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, 1);
    if (heldTimer == nullptr) {
        heldTimer = new Timer(instanceNum, [&] {
            engineWakeHeld();
        });
        heldTimer->setTimeout(20, true);
    }
    heldTimer->start();
    return true;
}

void ConnectionsManager::engineWakeHeld() {
    int64_t now = getCurrentTimeMonotonicMillis();
    if (engine->decidedAt == 0 && lastConnectionBytes == 0) {
        engine->decidedAt = now; // ChatPages.java has heard of it; what it asks for and cancels is on its way to this thread
    }
    if (now - engine->heldSince < ENGINE_HELD_AT_MOST && (engine->decidedAt == 0 || now - engine->decidedAt < ENGINE_DECIDED_FOR)) {
        return;
    }
    auto key = engine->keysByHandle.find(engine->heldSession);
    auto iter = key == engine->keysByHandle.end() ? engine->sessions.end() : engine->sessions.find(key->second);
    if (iter != engine->sessions.end() && !iter->second.paused) {
        mt_session_set_paused(EngineHost::getInstance()->engine(), engine->heldSession, 0);
    }
    engine->heldSession = 0;
    heldTimer->stop();
}

// 3. The word that an answer is there may be lost in the silence, and the engine gives it once. Then the server sends that answer first over every new connection,
// perhaps in one packet with all else that it has kept. Where that is longer than a connection carries, nothing ever comes again, and what has arrived already
// cannot be cancelled. The server keeps nothing for a session that it does not know. So when three connections in a row have brought a good deal, and nothing whole,
// the main session is given up for another, as after a start of the app, and what waits is asked for again (emulator run 52396260756: 46 chats, and no more).
void ConnectionsManager::engineBeginAnew() {
    auto main = std::find_if(engine->sessions.begin(), engine->sessions.end(), [](const auto &iter) { return iter.second.main; });
    if (main == engine->sessions.end() || main->second.broughtNothing < ENGINE_BROUGHT_NOTHING || engine->paused || main->second.paused) {
        return;
    }
    if (LOGS_ENABLED) DEBUG_D("account%d: engine nothing whole over %d connections: another session", instanceNum, main->second.broughtNothing);
    engine->heldSession = 0;
    engineDestroyMainSessions();
    getEngineSession(getDatacenterWithId(currentDatacenterId), ConnectionTypeGeneric); // the updates need one, though nothing may wait
    processRequestQueue(0, 0);
}

// While tgnet sleeps, the home datacenter's main session stays connected (offline, the engine's long ping timing)
// when the push connection is enabled: tgnet's push connection in its place, which the engine cannot be given (its
// session id is the engine's own, and account.registerDevice with token_type 7 needs it). An update arriving then
// wakes the app as an internal push does.
bool ConnectionsManager::engineSessionSleeps(bool main) {
    return engine->paused && !(main && pushConnectionEnabled && currentUserId != 0);
}

void ConnectionsManager::engineSetPaused(bool paused) {
    if (engine->paused == paused) {
        return;
    }
    engine->paused = paused;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine sessions %s", instanceNum, paused ? "paused" : "resumed");
    engine->connectingSince = 0;
    if (!paused && engine->mainStateFlags >= 0) {
        engineApplyConnectionState((uint32_t) engine->mainStateFlags);
    }
    if (paused && !engineSessionSleeps(true)) {
        // The push connection's stand-in must exist even with nothing to send (it is made by the first request).
        getEngineSession(getDatacenterWithId(currentDatacenterId), ConnectionTypeGeneric);
    }
    engineApplyPause();
}

void ConnectionsManager::engineApplyPause() {
    for (auto &iter : engine->sessions) {
        EngineSession &session = iter.second;
        bool sleeps = engineSessionSleeps(session.main);
        if (session.paused != sleeps) {
            session.paused = sleeps;
            mt_session_set_paused(EngineHost::getInstance()->engine(), session.handle, (uint8_t) sleeps);
        }
    }
}

void ConnectionsManager::engineNetworkChanged(bool available, int32_t type) {
    engine->connectingSince = 0;
    if (type != currentNetworkType) {
        engineForgetSilences();
        // Another network: the address that worked on the old one is only a guess.
        engine->workingAddresses.clear();
    }
    EngineHost::getInstance()->setNetwork(available, type);
}

bool ConnectionsManager::engineResolveCaptcha(int32_t requestToken, int32_t generation, std::string &token) {
    for (auto &runningRequest : runningRequests) {
        Request *request = runningRequest.get();
        if (request->requestToken != requestToken) {
            continue;
        }
        if (request->cancelled || request->completed || !request->awaitingCaptchaCheck || request->captchaCheckGeneration != generation || request->engineRequestId == 0) {
            return true;
        }
        request->awaitingCaptchaCheck = false;
        mt_session_resolve_recaptcha(EngineHost::getInstance()->engine(), request->engineSession, request->engineRequestId, engineString(token));
        if (LOGS_ENABLED) DEBUG_D("account%d: captcha result for engine request %" PRIu64 ", generation %d", instanceNum, request->engineRequestId, generation);
        return true;
    }
    return true;
}

// tgnet_engine.dat: the shared temporary keys, so a launch starts under them instead of a key exchange and bind per
// address class (a key is used only while bound to the datacenter's current permanent key with enough life left, so a
// stale file costs nothing); version 2 adds the working addresses with the network type they worked on, taken on a
// launch on the same type (a network without an IPv6 route otherwise costs each launch a connect timeout).
static const uint32_t ENGINE_TEMP_KEYS_VERSION = 2;

void ConnectionsManager::engineLoadTemporaryKeys() {
    engine->temporaryKeysFile = new Config(instanceNum, "tgnet_engine.dat");
    NativeByteBuffer *buffer = engine->temporaryKeysFile->readConfig();
    if (buffer == nullptr) {
        return;
    }
    bool error = false;
    uint32_t version = buffer->readUint32(&error);
    if ((version == 1 || version == 2) && !error) {
        uint32_t count = buffer->readUint32(&error);
        for (uint32_t a = 0; a < count && !error && a < 64; a++) {
            uint64_t keyClass = buffer->readUint64(&error);
            EngineTemporaryKey key;
            ByteArray *bytes = buffer->readByteArray(&error);
            if (bytes != nullptr) {
                key.key.assign(bytes->bytes, bytes->bytes + bytes->length);
                delete bytes;
            }
            key.keyId = buffer->readInt64(&error);
            key.expiresAt = buffer->readInt32(&error);
            key.boundTo = buffer->readInt64(&error);
            uint32_t saltCount = buffer->readUint32(&error);
            for (uint32_t b = 0; b < saltCount && !error && b < 64; b++) {
                MTSaltEntry salt{};
                salt.salt = buffer->readInt64(&error);
                salt.valid_since = buffer->readInt64(&error) / 1000.0;
                salt.valid_until = buffer->readInt64(&error) / 1000.0;
                key.salts.push_back(salt);
            }
            if (!error && key.key.size() == 256 && engineKeyId(key.key.data()) == key.keyId) {
                engine->temporaryKeys[keyClass] = std::move(key);
            }
        }
        if (version >= 2 && !error) {
            int32_t networkType = buffer->readInt32(&error);
            uint32_t addressCount = buffer->readUint32(&error);
            for (uint32_t a = 0; a < addressCount && !error && a < 64; a++) {
                uint64_t keyClass = buffer->readUint64(&error);
                std::string address = buffer->readString(&error);
                if (!error && networkType == currentNetworkType) {
                    engine->workingAddresses[keyClass] = address;
                }
            }
        }
    }
    buffer->reuse();
    if (LOGS_ENABLED) DEBUG_D("account%d: engine loaded %d temporary keys", instanceNum, (int32_t) engine->temporaryKeys.size());
}

void ConnectionsManager::engineSaveTemporaryKeys() {
    if (engine->temporaryKeysFile == nullptr) {
        return;
    }
    uint32_t size = 16;
    for (auto &iter : engine->workingAddresses) {
        size += 8 + 4 + (uint32_t) iter.second.size() + 4;
    }
    for (auto &iter : engine->temporaryKeys) {
        size += 8 + 260 + 8 + 4 + 8 + 4 + (uint32_t) std::min<size_t>(iter.second.salts.size(), 64) * 24;
    }
    NativeByteBuffer *buffer = BuffersStorage::getInstance().getFreeBuffer(size);
    buffer->writeInt32((int32_t) ENGINE_TEMP_KEYS_VERSION);
    buffer->writeInt32((int32_t) engine->temporaryKeys.size());
    for (auto &iter : engine->temporaryKeys) {
        EngineTemporaryKey &key = iter.second;
        buffer->writeInt64((int64_t) iter.first);
        buffer->writeByteArray(key.key.data(), (uint32_t) key.key.size());
        buffer->writeInt64(key.keyId);
        buffer->writeInt32(key.expiresAt);
        buffer->writeInt64(key.boundTo);
        size_t saltCount = std::min<size_t>(key.salts.size(), 64);
        buffer->writeInt32((int32_t) saltCount);
        for (size_t b = 0; b < saltCount; b++) {
            MTSaltEntry &salt = key.salts[b];
            buffer->writeInt64(salt.salt);
            buffer->writeInt64((int64_t) llround(salt.valid_since * 1000));
            buffer->writeInt64((int64_t) llround(salt.valid_until * 1000));
        }
    }
    buffer->writeInt32(currentNetworkType);
    buffer->writeInt32((int32_t) engine->workingAddresses.size());
    for (auto &iter : engine->workingAddresses) {
        buffer->writeInt64((int64_t) iter.first);
        buffer->writeString(iter.second);
    }
    buffer->limit(buffer->position());
    engine->temporaryKeysFile->writeConfig(buffer);
    buffer->reuse();
}

void ConnectionsManager::engineShareTemporaryKey(EngineSession &session, int64_t keyId, int32_t expiresAt, int64_t boundTo) {
    uint64_t keyClass = engineKeyClass(session.datacenterId, session.media);
    EngineTemporaryKey key;
    key.key = std::move(session.madeTemporaryKey);
    session.madeTemporaryKey.clear();
    key.keyId = keyId;
    key.expiresAt = expiresAt;
    key.boundTo = boundTo;
    key.salts = session.salts;
    engine->temporaryKeysPending.erase(keyClass);
    auto current = engine->temporaryKeys.find(keyClass);
    if (current != engine->temporaryKeys.end() && current->second.boundTo == boundTo && current->second.expiresAt >= expiresAt) {
        return;
    }
    MTTemporaryKey offer{};
    offer.key = MTBytes{key.key.data(), key.key.size()};
    offer.expires_at = key.expiresAt;
    offer.bound_to = key.boundTo;
    offer.salts = key.salts.empty() ? nullptr : key.salts.data();
    offer.salt_count = key.salts.size();
    int32_t offered = 0;
    for (auto &iter : engine->sessions) {
        EngineSession &sibling = iter.second;
        if (sibling.handle == session.handle || sibling.keyMaker || sibling.datacenterId != session.datacenterId || sibling.media != session.media || sibling.permanentKeyId != boundTo) {
            continue;
        }
        // Taken when the sibling next needs a key (it has none yet, or its own expires).
        mt_session_offer_temporary_key(EngineHost::getInstance()->engine(), sibling.handle, &offer);
        offered++;
    }
    if (LOGS_ENABLED) DEBUG_D("account%d: engine temporary key 0x%" PRIx64 " of dc%u%s shared, offered to %d sessions", instanceNum, keyId, session.datacenterId, session.media ? " media" : "", offered);
    engine->temporaryKeys[keyClass] = std::move(key);
    engineSaveTemporaryKeys();
}

// The longest a proxy check waits for its first answer, as tgnet's own (a ping on a Proxy connection, 10 s timeout).
static const int64_t ENGINE_PROXY_CHECK_TIMEOUT = 10000;
// A check ends when the proxy has refused it so often. Of 5,565 public proxies 957 did, and one of those answered at another
// time (the callers ask a second time). One refusal may be the network's, which had just changed.
static const int32_t ENGINE_PROXY_CHECK_REFUSALS = 2;

// Without the engine, too, it checks the proxies before the first key: tgnet's own connections check nothing then
// (Datacenter::getProxyConnection), and where Telegram is blocked, a new installation gets no key without a proxy that works.
bool ConnectionsManager::engineChecksProxies() {
    Datacenter *datacenter = getDatacenterWithId(DEFAULT_DATACENTER_ID);
    if (datacenter == nullptr || datacenter->hasPermanentAuthKey() || EngineHost::getInstance() == nullptr) {
        return false;
    }
    if (engine == nullptr) {
        engine = new EngineState();
    }
    return true;
}

void ConnectionsManager::engineCheckProxy(ProxyCheckInfo *proxyCheckInfo) {
    std::unique_ptr<ProxyCheckInfo> info(proxyCheckInfo);
    Datacenter *datacenter = getDatacenterWithId(DEFAULT_DATACENTER_ID);
    if (datacenter == nullptr) {
        info->onRequestTime(-1);
        return;
    }
    EngineSetupStorage storage;
    engineCollectAddresses(datacenter, false, ConnectionTypeGeneric, storage);
    if (storage.addresses.empty()) {
        info->onRequestTime(-1);
        return;
    }
    uint32_t datacenterId = datacenter->getDatacenterId();
    MTSessionSetup setup{};
    setup.datacenter_id = (int32_t) datacenterId;
    setup.obfuscation_dc_id = (int16_t) (datacenterId + (testBackend ? 10000 : 0));
    setup.role = MTSessionRoleWorker;
    setup.framing = MTFramingAbridged;
    setup.addresses = storage.addresses.data();
    setup.address_count = storage.addresses.size();
    engineFillProxy(setup.proxy, info->address, info->port, info->username, info->password, info->secret, storage);
    if (datacenter->hasPermanentAuthKey()) {
        ByteArray *authKey = datacenter->authKeyPerm;
        setup.auth_key = MTBytes{authKey->bytes, authKey->length};
        setup.time_difference = timeDifference;
    } else if (!engine->checksKey.empty() && engine->checksKeyDatacenterId == datacenterId) {
        setup.auth_key = MTBytes{(const uint8_t *) engine->checksKey.data(), engine->checksKey.size()};
        setup.time_difference = engine->checksTimeDifference;
    } else {
        // A new installation has no key, and where Telegram is blocked it gets none before a proxy works. Every check failed
        // there, of every proxy. So the check makes the key, through its proxy (engineKeepPermanentKey).
        setup.pfs_make_permanent_key = 1;
        setup.time_difference = timeDifference;
    }
    storage.publicKeys.push_back(storage.keep(testBackend ? ENGINE_TEST_KEY : ENGINE_PRODUCTION_KEY));
    setup.public_keys_pem = storage.publicKeys.data();
    setup.public_key_count = storage.publicKeys.size();
    setup.pfs_lifetime = ENGINE_TEMP_KEY_LIFETIME;
    // Proxy Lists, round 14: the check runs under the datacenter's bound temporary key when there is one, as the
    // worker sessions do (engineCreateSession), not under a key it makes and binds itself through the proxy. That is
    // about three round trips less: on the emulator a check took about five and timed out (10 s) from a 1.8 s round
    // trip on, while the proxy itself worked (run 49372842169; the owner saw working proxies marked Unavailable).
    MTTemporaryKey temporaryKey{};
    auto shared = engine->temporaryKeys.find(engineKeyClass(datacenterId, false));
    if (shared != engine->temporaryKeys.end() && shared->second.boundTo == datacenter->getPermanentAuthKeyId() &&
        shared->second.expiresAt >= getCurrentTime() + ENGINE_TEMP_KEY_MIN_LEFT) {
        EngineTemporaryKey &key = shared->second;
        temporaryKey.key = MTBytes{key.key.data(), key.key.size()};
        temporaryKey.expires_at = key.expiresAt;
        temporaryKey.bound_to = key.boundTo;
        temporaryKey.salts = key.salts.empty() ? nullptr : key.salts.data();
        temporaryKey.salt_count = key.salts.size();
        setup.pfs_temporary_key = &temporaryKey;
    }
    engineFillEnvironment(storage.environment, storage.environmentStrings, &storage.params, false);
    setup.environment = &storage.environment;
    setup.online = 1;
    setup.keep_connected = 1;
    setup.request_timeout = 5;
    EngineHost *host = EngineHost::getInstance();
    uint64_t handle = host->createSession(instanceNum, setup);
    if (handle == 0) {
        info->onRequestTime(-1);
        return;
    }
    TL_help_getConfig request;
    NativeByteBuffer *buffer = BuffersStorage::getInstance().getFreeBuffer(request.getObjectSize());
    request.serializeToStream(buffer);
    MTRequest value{};
    value.id = host->nextRequestId();
    value.body = MTBytes{buffer->bytes(), buffer->position()};
    value.flags = MTRequestFlagWithoutUpdates;
    mt_session_send(host->engine(), handle, &value);
    buffer->reuse();
    EngineProxyCheck &check = engine->proxyChecks[handle];
    check.info = std::move(info);
    check.startTime = getCurrentTimeMonotonicMillis();
    check.datacenterId = datacenterId;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine proxy check %" PRId64 " on session %" PRIu64 "%s", instanceNum, check.info->pingId, handle, setup.pfs_temporary_key != nullptr ? " (bound key)" : setup.pfs_make_permanent_key ? " (no key yet)" : " (own key)");
}

void ConnectionsManager::engineCheckProxyTimeouts() {
    int64_t now = getCurrentTimeMonotonicMillis();
    for (auto iter = engine->proxyChecks.begin(); iter != engine->proxyChecks.end();) {
        ProxyCheckInfo *info = iter->second.info.get();
        if (info->answered > 0 || now - iter->second.startTime < (info->timeout > 0 ? info->timeout : ENGINE_PROXY_CHECK_TIMEOUT)) {
            iter++;
            continue;
        }
        if (LOGS_ENABLED) DEBUG_D("account%d: engine proxy check %" PRId64 " timed out", instanceNum, info->pingId);
        info->onRequestTime(-1);
        EngineHost::getInstance()->destroySession(iter->first);
        iter = engine->proxyChecks.erase(iter);
    }
}

// The checks that have their first answer: the next question, or the end if the connection has fallen silent. Returns whether any goes on.
bool ConnectionsManager::engineProceedProxyChecks(int64_t now) {
    std::vector<uint64_t> silent;
    bool goesOn = false;
    for (auto &iter : engine->proxyChecks) {
        ProxyCheckInfo *info = iter.second.info.get();
        if (info->answered == 0) {
            continue;
        }
        if (proxyFellSilent(info, now)) {
            silent.push_back(iter.first);
            continue;
        }
        goesOn = true;
        if (nextProxyQuestion(info, now)) {
            EngineHost *host = EngineHost::getInstance();
            MTRequest value{};
            value.id = host->nextRequestId();
            value.body = MTBytes{(const uint8_t *) &ENGINE_SMALLEST_QUESTION, sizeof(ENGINE_SMALLEST_QUESTION)};
            value.flags = MTRequestFlagWithoutUpdates;
            mt_session_send(host->engine(), iter.first, &value);
        }
    }
    for (uint64_t handle : silent) {
        engineEndProxyCheck(handle, engine->proxyChecks[handle].info->failed(now));
    }
    return goesOn;
}

void ConnectionsManager::engineEndProxyCheck(uint64_t handle, int64_t time) {
    auto iter = engine->proxyChecks.find(handle);
    if (iter == engine->proxyChecks.end()) {
        return;
    }
    ProxyCheckInfo *info = iter->second.info.get();
    if (LOGS_ENABLED) DEBUG_D("account%d: engine proxy check %" PRId64 ": %d of %d answered, the first in %" PRId64 " ms", instanceNum, info->pingId, info->answered, info->questions, info->ping);
    info->onRequestTime(time);
    EngineHost::getInstance()->destroySession(handle);
    engine->proxyChecks.erase(iter);
}

// tgnet asks Java for backup addresses (DNS-over-HTTPS, help.configSimple) when its home connection keeps failing for
// 20 s (5 s for a blocked client) with no proxy (onConnectionClosed); the engine has no such callback, so the main
// session's time spent connecting stands for it. The answer comes back through applyDnsConfig as tgnet's.
void ConnectionsManager::engineApplyConnectionState(uint32_t flags) {
    ConnectionState state;
    // The engine's Connected is the transport, before any answer; until there is one, UpdatingConnectionContext comes with it
    // (AwaitingKeyBinding: the server answers, and only the key is not bound yet). Connected means here what it means with
    // tgnet's own connection, data from the server (onConnectionDataReceived): a proxy whose port is open and that passes
    // nothing on was "Connected" within a moment, again and again, while no chat loaded.
    bool answered = (flags & MTConnectionStateUpdatingConnectionContext) == 0 || (flags & MTConnectionStateAwaitingKeyBinding) != 0;
    if ((flags & MTConnectionStateNetworkAvailable) == 0) {
        state = ConnectionStateWaitingForNetwork;
    } else if ((flags & MTConnectionStateConnected) != 0 && answered) {
        state = ConnectionStateConnected;
    } else {
        state = proxyAddress.empty() ? ConnectionStateConnecting : ConnectionStateConnectingViaProxy;
    }
    // What resets the backup address timer is hearing from the server (engineHeardFromServer), as tgnet's connection counts
    // only useful data.
    if (state == ConnectionStateWaitingForNetwork) {
        // No network is no verdict on the addresses: the time counts from when there is one.
        engine->connectingSince = 0;
    } else if (state != ConnectionStateConnected && engine->connectingSince == 0) {
        engine->connectingSince = getCurrentTimeMonotonicMillis();
    }
    if (state != connectionState) {
        if (LOGS_ENABLED) DEBUG_D("account%d: engine connection state %d -> %d (flags 0x%x)", instanceNum, connectionState, state, flags);
        connectionState = state;
        if (delegate != nullptr) {
            delegate->onConnectionStateChanged(connectionState, instanceNum);
        }
    }
}

void ConnectionsManager::engineHeardFromServer(EngineSession &session) {
    if (session.main || (session.keyMaker && session.datacenterId == currentDatacenterId)) {
        engine->connectingSince = 0;
        engine->lastSignOfLife = session.heardAt = getCurrentTimeMonotonicMillis();
        session.brought = true;
    }
}

void ConnectionsManager::engineCheckReachability() {
    if (engine->connectingSince == 0 || engine->paused || !networkAvailable || !proxyAddress.empty() || delegate == nullptr) {
        return;
    }
    int64_t now = getCurrentTimeMonotonicMillis();
    int64_t limit = clientBlocked ? 5000 : 20000;
    if (now - engine->connectingSince < limit) {
        return;
    }
    engine->connectingSince = now;
    requestingSecondAddressByTlsHashMismatch = false;
    requestingSecondAddress = 0;
    if (LOGS_ENABLED) DEBUG_D("account%d: engine main session connecting for %d s, requesting backup addresses", instanceNum, (int32_t) (limit / 1000));
    delegate->onRequestNewServerIpAndPort(requestingSecondAddress, instanceNum);
}

void ConnectionsManager::processRequestQueueEngine() {
    engineCheckProxyTimeouts();
    std::map<uint32_t, uint32_t> downloadRunning;
    std::map<uint32_t, uint32_t> downloadCancelRunning;
    std::vector<uint32_t> unknownDatacenters;
    std::vector<Datacenter *> keylessDatacenters;
    std::vector<Datacenter *> unauthorized;

    int64_t currentTimeMillis = getCurrentTimeMonotonicMillis();
    auto currentTime = (int32_t) (currentTimeMillis / 1000);
    uint32_t genericRunning = 0;
    uint32_t uploadRunning = 0;

    auto admit = [&](Request *request, uint32_t datacenterId) -> Datacenter * {
        Datacenter *datacenter = getDatacenterWithId(datacenterId);
        if (datacenter == nullptr) {
            if (std::find(unknownDatacenters.begin(), unknownDatacenters.end(), datacenterId) == unknownDatacenters.end()) {
                unknownDatacenters.push_back(datacenterId);
            }
            return nullptr;
        }
        if (datacenter->isCdnDatacenter) {
            request->requestFlags |= RequestFlagEnableUnauthorized;
        }
        if (!datacenter->hasPermanentAuthKey()) {
            if (std::find(keylessDatacenters.begin(), keylessDatacenters.end(), datacenter) == keylessDatacenters.end()) {
                keylessDatacenters.push_back(datacenter);
            }
            return nullptr;
        }
        if (!(request->requestFlags & RequestFlagEnableUnauthorized) && !datacenter->authorized && request->datacenterId != DEFAULT_DATACENTER_ID && request->datacenterId != currentDatacenterId) {
            if (std::find(unauthorized.begin(), unauthorized.end(), datacenter) == unauthorized.end()) {
                unauthorized.push_back(datacenter);
            }
            return nullptr;
        }
        return datacenter;
    };

    for (auto iter = runningRequests.begin(); iter != runningRequests.end();) {
        Request *request = iter->get();
        if (request->cancelled) {
            if (request->doNotClearOnDrop && currentTime > request->clearAfter) {
                iter = runningRequests.erase(iter);
            } else {
                iter++;
            }
            continue;
        }
        if (engineRefusePiece(request)) {
            iter = runningRequests.erase(iter);
            continue;
        }
        uint32_t datacenterId = request->datacenterId;
        if (datacenterId == DEFAULT_DATACENTER_ID) {
            if (movingToDatacenterId != DEFAULT_DATACENTER_ID) {
                iter++;
                continue;
            }
            datacenterId = currentDatacenterId;
        }
        switch (request->connectionType & 0x0000ffff) {
            case ConnectionTypeGeneric:
                if (!request->failedByFloodWait) {
                    genericRunning++;
                }
                break;
            case ConnectionTypeDownload: {
                auto &map = request->isCancelRequest() ? downloadCancelRunning : downloadRunning;
                map[datacenterId]++;
                break;
            }
            case ConnectionTypeUpload:
                uploadRunning++;
                break;
            default:
                break;
        }

        if (request->requestFlags & RequestFlagTryDifferentDc) {
            int32_t requestStartTime = request->startTime;
            int32_t timeout = 30;
            if (updatingDcSettings && dynamic_cast<TL_help_getConfig *>(request->rawRequest)) {
                requestStartTime = updatingDcStartTime;
                updatingDcStartTime = currentTime;
                timeout = 60;
            }
            if (request->startTime != 0 && abs(currentTime - requestStartTime) >= timeout) {
                if (LOGS_ENABLED) DEBUG_D("move %s to requestsQueue", typeid(*request->rawRequest).name());
                engineCancelRequest(request);
                requestsQueue.push_back(std::move(*iter));
                iter = runningRequests.erase(iter);
                continue;
            }
        }

        // In the engine: it keeps the request through reconnects and new sessions until an answer comes.
        if (request->engineRequestId != 0 || request->awaitingIntegrityCheck || request->awaitingCaptchaCheck || currentTime < request->minStartTime) {
            iter++;
            continue;
        }

        // The error policy (processRequestResult) let it go again.
        Datacenter *datacenter = admit(request, datacenterId);
        EngineSession *session = datacenter != nullptr ? getEngineSession(datacenter, engineConnectionType(request)) : nullptr;
        if (session != nullptr) {
            request->retryCount++;
            if ((request->connectionType & ConnectionTypeDownload) && !request->premiumFloodWait && !request->failedByFloodWait &&
                request->retryCount >= ((request->requestFlags & RequestFlagForceDownload) ? 10u : 6u)) {
                // As tgnet's own loop: a download that keeps failing ends with RETRY_LIMIT.
                TL_error error;
                error.code = -123;
                error.text = "RETRY_LIMIT";
                int32_t dcId = request->datacenterId != DEFAULT_DATACENTER_ID ? request->datacenterId : currentDatacenterId;
                request->onComplete(nullptr, &error, currentNetworkType, 0, 0, dcId);
                iter = runningRequests.erase(iter);
                continue;
            }
            engineSendRequest(request, session);
        }
        iter++;
    }

    DownloadRequestBudget downloadBudget(currentUserPremium);
    for (const auto &request : runningRequests) {
        if (!request->cancelled && (request->connectionType & 0xffff) == ConnectionTypeDownload) {
            uint32_t datacenterId = request->datacenterId == DEFAULT_DATACENTER_ID ? currentDatacenterId : request->datacenterId;
            downloadBudget.account(datacenterId, (request->requestFlags & RequestFlagSmallDownload) != 0, engineDownloadSize(request.get()));
        }
    }

    for (auto iter = requestsQueue.begin(); iter != requestsQueue.end();) {
        Request *request = iter->get();
        if (request->cancelled || engineRefusePiece(request)) {
            iter = requestsQueue.erase(iter);
            continue;
        }
        uint32_t datacenterId = request->datacenterId;
        if (datacenterId == DEFAULT_DATACENTER_ID) {
            if (movingToDatacenterId != DEFAULT_DATACENTER_ID) {
                iter++;
                continue;
            }
            datacenterId = currentDatacenterId;
        }

        if (request->requestFlags & RequestFlagTryDifferentDc) {
            int32_t requestStartTime = request->startTime;
            int32_t timeout = 30;
            if (updatingDcSettings && dynamic_cast<TL_help_getConfig *>(request->rawRequest)) {
                requestStartTime = updatingDcStartTime;
                timeout = 60;
            } else {
                request->startTime = 0;
                request->startTimeMillis = 0;
            }
            if (requestStartTime != 0 && abs(currentTime - requestStartTime) >= timeout) {
                std::vector<uint32_t> allDc;
                for (auto &datacenter : datacenters) {
                    if (datacenter.first == datacenterId || datacenter.second->isCdnDatacenter) {
                        continue;
                    }
                    allDc.push_back(datacenter.first);
                }
                if (!allDc.empty()) {
                    uint8_t index;
                    RAND_bytes(&index, 1);
                    datacenterId = allDc[index % allDc.size()];
                    if (dynamic_cast<TL_help_getConfig *>(request->rawRequest)) {
                        updatingDcStartTime = currentTime;
                        request->datacenterId = datacenterId;
                    } else {
                        currentDatacenterId = datacenterId;
                        engineDestroyMainSessions();
                    }
                }
            }
        }

        if ((request->requestFlags & RequestFlagInvokeAfter) && !engine->retryingChained.empty()) {
            // A chained request ahead waits for its retry in the engine; this one would not be chained to it.
            iter++;
            continue;
        }
        Datacenter *datacenter = admit(request, datacenterId);
        if (datacenter == nullptr) {
            iter++;
            continue;
        }

        switch (request->connectionType & 0x0000ffff) {
            case ConnectionTypeGeneric:
            case ConnectionTypeGenericMedia:
                if (genericRunning >= MAX_GENERAL_REQUESTS) {
                    iter++;
                    continue;
                }
                genericRunning++;
                break;
            case ConnectionTypeDownload: {
                if (!networkAvailable) {
                    iter++;
                    continue;
                }
                uint32_t bytes = engineDownloadSize(request);
                if (bytes != 0) {
                    if (!downloadBudget.acquire(datacenterId, (request->requestFlags & RequestFlagSmallDownload) != 0, bytes)) {
                        iter++;
                        continue;
                    }
                    break;
                }
                auto &map = request->isCancelRequest() ? downloadCancelRunning : downloadRunning;
                uint32_t max = request->isCancelRequest() ? MAX_DOWNLOAD_REQUESTS_CANCELS : (currentUserPremium ? MAX_DOWNLOAD_REQUESTS_PREMIUM : MAX_DOWNLOAD_REQUESTS);
                if (map[datacenterId] >= max) {
                    iter++;
                    continue;
                }
                map[datacenterId]++;
                break;
            }
            case ConnectionTypeUpload:
                if (!networkAvailable || uploadRunning >= MAX_UPLOAD_REQUESTS) {
                    iter++;
                    continue;
                }
                uploadRunning++;
                break;
            case ConnectionTypeTemp:
                if (!networkAvailable) {
                    iter++;
                    continue;
                }
                break;
            default:
                break;
        }

        EngineSession *session = getEngineSession(datacenter, engineConnectionType(request));
        if (session == nullptr) {
            iter++;
            continue;
        }
        engineSendRequest(request, session);
        runningRequests.push_back(std::move(*iter));
        iter = requestsQueue.erase(iter);
    }

    if (!unknownDatacenters.empty()) {
        updateDcSettings(0, false, false);
    }
    for (auto datacenter : keylessDatacenters) {
        engineMakeAuthKey(datacenter);
    }
    if (currentUserId) {
        for (auto datacenter : unauthorized) {
            uint32_t id = datacenter->getDatacenterId();
            if (id != currentDatacenterId && id != movingToDatacenterId && !datacenter->isExportingAuthorization()) {
                datacenter->exportAuthorization();
            }
        }
    }
}

// The permanent key that a key maker has made, or the check of a proxy where there was none.
void ConnectionsManager::engineKeepPermanentKey(Datacenter *datacenter, EngineEvent &event) {
    uint32_t datacenterId = datacenter->getDatacenterId();
    uint8_t hash[SHA_DIGEST_LENGTH];
    SHA1(event.payloadData(), 256, hash);
    datacenter->authKeyPerm = new ByteArray((uint8_t *) event.payloadData(), 256);
    datacenter->authKeyPermId = *((int64_t *) (hash + 12));
    engine->permanentKeysMadeAt[datacenterId] = getCurrentTimeMonotonicMillis();
    if (datacenterId == currentDatacenterId || engine->sessions.empty()) {
        timeDifference = (int32_t) lround(event.value1);
    }
    saveConfig();
    if (LOGS_ENABLED) DEBUG_D("account%d: engine made the permanent key 0x%" PRIx64 " of dc%u", instanceNum, datacenter->authKeyPermId, datacenterId);
    processRequestQueue(AllConnectionTypes, datacenterId);
}

void ConnectionsManager::onEngineEvent(uint64_t handle, EngineEvent &event) {
    if (engine == nullptr) {
        return;
    }
    auto checkIter = engine->proxyChecks.find(handle);
    if (checkIter != engine->proxyChecks.end()) {
        EngineProxyCheck &check = checkIter->second;
        if (event.kind == MTEventKindCompleted || event.kind == MTEventKindFailed) {
            if (event.kind == MTEventKindFailed && check.info->answered == 0) {
                engineEndProxyCheck(handle, -1);
            } else if (onProxyCheckAnswer(check.info.get(), (int64_t) (event.value2 * 1000))) {
                // The first request's own time on the wire, without the key exchange before it.
                engineEndProxyCheck(handle, check.info->passed(getCurrentTimeMonotonicMillis()));
            }
        } else if (event.kind == MTEventKindConnectionDropped && check.info->answered > 0) {
            int64_t now = getCurrentTimeMonotonicMillis(); // the engine would go on with the next connection
            engineEndProxyCheck(handle, event.text == "closed" || event.text == "io_error" ? check.info->closed(now) : check.info->failed(now));
        } else if (event.kind == MTEventKindConnectionDropped && (event.flags & 1) == 0 && (event.text == "io_error" || event.text == "protocol") &&
                   ++check.refusals == ENGINE_PROXY_CHECK_REFUSALS) {
            // Refused or reset, or answered as no MTProxy with this secret does: the engine would go on until the time is up.
            if (LOGS_ENABLED) DEBUG_D("account%d: engine proxy check %" PRId64 " refused (%s)", instanceNum, check.info->pingId, event.text.c_str());
            check.info->onRequestTime(-1);
            EngineHost::getInstance()->destroySession(handle);
            engine->proxyChecks.erase(checkIter);
        } else if (event.kind == MTEventKindAuthKeyCreated && (event.flags & MTAuthKeyCreatedPermanent) != 0 && event.payloadLength() == 256) {
            Datacenter *datacenter = getDatacenterWithId(check.datacenterId);
            if (!engineMode) {
                // tgnet's connections make their own; this one spares the next checks the exchange.
                engine->checksKey.assign((const char *) event.payloadData(), event.payloadLength());
                engine->checksKeyDatacenterId = check.datacenterId;
                engine->checksTimeDifference = event.value1;
            } else if (datacenter != nullptr && !datacenter->hasPermanentAuthKey()) {
                auto maker = engine->sessions.find(engineSessionKey(check.datacenterId, ENGINE_KEY_MAKER_TYPE));
                if (maker != engine->sessions.end()) {
                    uint64_t makerHandle = maker->second.handle;
                    engine->keysByHandle.erase(makerHandle);
                    engine->sessions.erase(maker);
                    EngineHost::getInstance()->destroySession(makerHandle);
                }
                engineKeepPermanentKey(datacenter, event);
            }
        }
        return;
    }
    auto keyIter = engine->keysByHandle.find(handle);
    if (keyIter == engine->keysByHandle.end()) {
        return;
    }
    auto sessionIter = engine->sessions.find(keyIter->second);
    if (sessionIter == engine->sessions.end()) {
        return;
    }
    EngineSession &session = sessionIter->second;

    switch (event.kind) {
        case MTEventKindCompleted:
        case MTEventKindFailed:
        case MTEventKindAcknowledged:
        case MTEventKindVerificationRequired:
        case MTEventKindRetryDecisionRequired:
            if (event.kind != MTEventKindFailed || event.code > 0) {
                engineHeardFromServer(session);
            }
            if (session.arriving == event.requestId && event.kind != MTEventKindAcknowledged) {
                session.arriving = 0;
            }
            if (event.kind == MTEventKindCompleted) {
                session.connectedInVain = 0;
                if (session.aside) {
                    session.heardAt = getCurrentTimeMonotonicMillis();
                    engine->asideInVain = 0;
                }
            }
            onEngineRequestEvent(session, event);
            break;
        case MTEventKindProgress:
            session.arriving = event.requestId;
            session.arrivingBytes = (int64_t) event.value2;
            session.heardAt = getCurrentTimeMonotonicMillis();
            break;
        case MTEventKindUpdate: {
            engineHeardFromServer(session);
            size_t length = event.payloadLength();
            if (!session.main || length < 4 || delegate == nullptr) {
                break;
            }
            auto data = (uint8_t *) event.payloadData();
            uint32_t constructor = (uint32_t) data[0] | ((uint32_t) data[1] << 8) | ((uint32_t) data[2] << 16) | ((uint32_t) data[3] << 24);
            if (session.skipNextUpdatesTooLong && constructor == ENGINE_UPDATES_TOO_LONG) {
                // The engine reported this one as UpdatesReset already: one getDifference, not two.
                session.skipNextUpdatesTooLong = false;
                break;
            }
            session.skipNextUpdatesTooLong = false;
            if (networkPaused) {
                // In tgnet's sleep this session stands for its push connection (engineSessionSleeps), which the server
                // sends an updatesTooLong only for what deserves a push; this session gets every update, so it wakes
                // tgnet (its keep time, as a push does) at most every 30 s.
                int64_t now = getCurrentTimeMonotonicMillis();
                if (engine->lastUpdateWake == 0 || now - engine->lastUpdateWake >= 30000) {
                    engine->lastUpdateWake = now;
                    lastPauseTime = now;
                    if (LOGS_ENABLED) DEBUG_D("account%d: engine update while sleeping: internal push", instanceNum);
                    delegate->onInternalPushReceived(instanceNum);
                }
            }
            NativeByteBuffer buffer(data, (uint32_t) length);
            delegate->onUnparsedMessageReceived(0, &buffer, ConnectionTypeGeneric, instanceNum);
            break;
        }
        case MTEventKindUpdatesReset:
            if (session.main) {
                session.skipNextUpdatesTooLong = (event.flags & MTUpdatesResetPending) == 0;
                if (LOGS_ENABLED) DEBUG_D("account%d: engine updates reset on dc%u (flags %u)", instanceNum, session.datacenterId, event.flags);
                if (currentUserId && delegate != nullptr) {
                    delegate->onSessionCreated(instanceNum);
                }
            }
            break;
        case MTEventKindTimeDifferenceUpdated: {
            auto difference = (int32_t) lround(event.value1);
            if (difference != timeDifference) {
                if (LOGS_ENABLED) DEBUG_D("account%d: engine time difference %d -> %d", instanceNum, timeDifference, difference);
                timeDifference = difference;
                saveConfig();
            }
            break;
        }
        case MTEventKindConnectionState: {
            // The home datacenter's key maker stands for the main session before login (no permanent key, no main).
            bool homeKeyMaker = session.keyMaker && session.datacenterId == currentDatacenterId;
            if (session.aside) {
                bool connected = (event.flags & MTConnectionStateConnected) != 0;
                if (connected && !session.connected) {
                    engineNoteConnected(session);
                }
                session.connected = connected;
            }
            if (!session.main && !homeKeyMaker) {
                break;
            }
            if ((event.flags & MTConnectionStateConnected) != 0 && (engine->mainStateFlags == -1 || (engine->mainStateFlags & MTConnectionStateConnected) == 0)) {
                engineNoteConnected(session); // the server has answered. What the last connection did not bring is not counted here.
            }
            engine->mainStateFlags = event.flags;
            if (!engine->paused && networkAvailable) {
                // A session that sleeps says there is none. This one does for the moment that another connection takes (engineSpare, engineHoldForPages): auto-switch
                // ended its round for that, "no network" (private run p61).
                engine->mainStateFlags |= MTConnectionStateNetworkAvailable;
            }
            // In tgnet's sleep (a background account) tgnet keeps the state it had, as its suspended connections do;
            // engineSetPaused shows the latest on wake.
            if (!engine->paused) {
                engineApplyConnectionState((uint32_t) engine->mainStateFlags);
                if (engine->sparing) {
                    engineTellOnline();
                }
            }
            break;
        }
        case MTEventKindPong:
            engineHeardFromServer(session);
            if (session.main && event.value1 > 0) {
                // Java takes it off download times for the bandwidth estimate, as tgnet's own ping (ms).
                auto rtt = (int32_t) lround(event.value1 * 1000);
                currentPingTimeLive = currentPingTimeLive == 0 ? rtt : (rtt + currentPingTimeLive) / 2;
                engine->pings.push_back(rtt);
                if (engine->pings.size() > 8) {
                    engine->pings.pop_front();
                }
            }
            break;
        case MTEventKindNetworkUsage:
            session.received += (int64_t) event.integer1;
            if (event.integer1 > 0) {
                session.heardAt = getCurrentTimeMonotonicMillis();
                if ((session.main || session.aside) && session.connectedAt != 0 && session.received >= ENGINE_NEXT_TO_NOTHING) {
                    session.speed = std::max(session.speed, (int32_t) std::min<int64_t>(session.received * 1000 / std::max<int64_t>(session.heardAt - session.connectedAt, 500), INT32_MAX));
                }
            }
            if (delegate != nullptr) {
                if (event.integer2 > 0) {
                    delegate->onBytesSent((int32_t) event.integer2, currentNetworkType, instanceNum);
                }
                if (event.integer1 > 0) {
                    delegate->onBytesReceived((int32_t) event.integer1, currentNetworkType, instanceNum);
                }
            }
            break;
        case MTEventKindAuthKeyCreated: {
            engineHeardFromServer(session);
            session.keySilences = 0;
            session.keyAgainAt = 0;
            if (!session.keyMaker && (event.flags & MTAuthKeyCreatedTemporary) != 0 && event.payloadLength() == 256) {
                // Shared once the server bound it (TemporaryKeyInUse).
                session.madeTemporaryKey.assign(event.payloadData(), event.payloadData() + 256);
                session.madeTemporaryKeyExpiresAt = (int32_t) event.integer2;
                break;
            }
            if (!session.keyMaker || (event.flags & MTAuthKeyCreatedPermanent) == 0 || event.payloadLength() != 256) {
                break;
            }
            uint32_t datacenterId = session.datacenterId;
            Datacenter *datacenter = getDatacenterWithId(datacenterId);
            uint64_t makerHandle = session.handle;
            engine->keysByHandle.erase(makerHandle);
            engine->sessions.erase(sessionIter);
            EngineHost::getInstance()->destroySession(makerHandle);
            if (datacenter == nullptr || datacenter->hasPermanentAuthKey()) {
                break;
            }
            engineKeepPermanentKey(datacenter, event);
            break;
        }
        case MTEventKindAddressResult: {
            auto index = (size_t) event.integer1;
            if (index >= session.addresses.size()) {
                break;
            }
            uint64_t keyClass = engineKeyClass(session.datacenterId, session.media);
            auto working = engine->workingAddresses.find(keyClass);
            if (event.code != 0) {
                if (working == engine->workingAddresses.end() || working->second != session.addresses[index]) {
                    engine->workingAddresses[keyClass] = session.addresses[index];
                    engineSaveTemporaryKeys();
                }
            } else if (working != engine->workingAddresses.end() && working->second == session.addresses[index]) {
                engine->workingAddresses.erase(working);
                engineSaveTemporaryKeys();
            }
            break;
        }
        case MTEventKindTemporaryKeyInUse: {
            session.temporaryKeyId = event.integer1;
            bool madeHere = (event.flags & 1) == 0;
            if (madeHere && session.madeTemporaryKey.size() == 256 && engineKeyId(session.madeTemporaryKey.data()) == event.integer1) {
                engineShareTemporaryKey(session, event.integer1, (int32_t) event.integer2, (int64_t) event.requestId);
                processRequestQueue(0, 0);
            }
            break;
        }
        case MTEventKindTemporaryKeyDropped: {
            for (auto iter = engine->temporaryKeys.begin(); iter != engine->temporaryKeys.end(); iter++) {
                if (iter->second.keyId == event.integer1) {
                    engine->temporaryKeys.erase(iter);
                    engineSaveTemporaryKeys();
                    break;
                }
            }
            break;
        }
        case MTEventKindSaltsUpdated: {
            session.salts = event.salts;
            auto shared = engine->temporaryKeys.find(engineKeyClass(session.datacenterId, session.media));
            if (shared != engine->temporaryKeys.end() && shared->second.keyId == session.temporaryKeyId) {
                shared->second.salts = event.salts;
                engineSaveTemporaryKeys();
            }
            break;
        }
        case MTEventKindAuthKeyCreationFailed:
            engineDropPendingKey(engine, session.handle);
            if (event.text.find("timeout") != std::string::npos) {
                engineNoteKeySilence(session);
            } else {
                session.keySilences = 0;
            }
            if (session.keyMaker) {
                Datacenter *datacenter = getDatacenterWithId(session.datacenterId);
                if (datacenter != nullptr && datacenter->isCdnDatacenter) {
                    // Maybe a stale CDN key: help.getCdnConfig again (tgnet reloads it on a fingerprint mismatch).
                    engine->cdnKeys.erase((int32_t) session.datacenterId);
                }
            }
            if (LOGS_ENABLED) DEBUG_E("account%d: engine key exchange with dc%u failed: %s", instanceNum, session.datacenterId, event.text.c_str());
            break;
        case MTEventKindAuthorizationRequired:
        case MTEventKindSoftAuthReset:
            // tgnet's own 401 / 406 handling (processRequestResult) decides on logout.
            if (LOGS_ENABLED) DEBUG_D("account%d: engine dc%u kind %d %s", instanceNum, session.datacenterId, event.kind, event.text.c_str());
            break;
        case MTEventKindPermanentKeyInvalid: {
            // The server refuses binds to the permanent key: it does not know it any more. tgnet does what its own
            // bind refusal (ENCRYPTED_MESSAGE_INVALID) leads to: a foreign datacenter's key and authorization go and
            // are made again; on the home datacenter the account is logged out (before login only the key goes).
            uint32_t datacenterId = session.datacenterId;
            bool home = datacenterId == currentDatacenterId;
            auto &refused = engine->refusedPermanentKeys;
            if (std::find(refused.begin(), refused.end(), session.permanentKeyId) != refused.end()) {
                break;
            }
            refused.push_back(session.permanentKeyId);
            if (LOGS_ENABLED) DEBUG_E("account%d: engine: dc%u does not know permanent key 0x%" PRIx64 "%s", instanceNum, datacenterId, session.permanentKeyId, home && currentUserId ? ", logging out" : ", making a new one");
            if (home && currentUserId && delegate != nullptr) {
                delegate->onLogout(instanceNum);
                cleanUp(true, -1);
            } else {
                cleanUp(true, (int32_t) datacenterId);
            }
            break;
        }
        case MTEventKindAuthKeyInvalid:
        case MTEventKindTemporaryKeyRejected:
        case MTEventKindTemporaryKeyBindFailed:
            engineDropPendingKey(engine, session.handle);
        case MTEventKindConnectionDropped:
            if (event.kind == MTEventKindConnectionDropped) {
                if (session.main && (event.text == "ping_timeout" || event.text == "read_timeout" || event.text == "request_timeout" || event.text == "probe_timeout")) {
                    engineNoteSilence();
                }
                if (session.aside) {
                    session.connected = false;
                    engineNoteAsideInVain(session);
                }
                engineAnswerCutOff(session);
                if (session.main || session.aside) {
                    engineHoldForPages(session);
                }
            }
            if (LOGS_ENABLED) DEBUG_W("account%d: engine dc%u type 0x%x event %d code %d %s", instanceNum, session.datacenterId, session.connectionType, event.kind, event.code, event.text.c_str());
            break;
        default:
            break;
    }
}

void ConnectionsManager::onEngineRequestEvent(EngineSession &session, EngineEvent &event) {
    MTEngine *mtEngine = EngineHost::getInstance()->engine();
    auto mapped = engine->requests.find(event.requestId);
    if (mapped == engine->requests.end()) {
        if (event.kind == MTEventKindVerificationRequired || event.kind == MTEventKindRetryDecisionRequired) {
            mt_session_fail_request(mtEngine, session.handle, event.requestId, -2000, engineString("CANCELLED_REQUEST"));
        }
        return;
    }
    int32_t token = mapped->second;
    auto iter = runningRequests.begin();
    for (; iter != runningRequests.end(); iter++) {
        if (iter->get()->requestToken == token && iter->get()->engineRequestId == event.requestId) {
            break;
        }
    }
    if (iter == runningRequests.end()) {
        engine->requests.erase(mapped);
        return;
    }
    Request *request = iter->get();

    switch (event.kind) {
        case MTEventKindAcknowledged:
            request->onQuickAck();
            return;
        case MTEventKindRetryDecisionRequired: {
            // Chained requests only (engineSendRequest): processRequestResult's rule for a server error or a flood
            // wait, the engine waits out the delay with the request still heading its chain.
            uint32_t flags = request->requestFlags;
            bool retryServerErrors = (flags & RequestFlagFailOnServerErrors) == 0 || event.text.find("AUTH_RESTART") != std::string::npos;
            bool retry;
            if (event.code == 420) {
                retry = (retryServerErrors || (flags & RequestFlagFailOnServerErrorsExceptFloodWait) != 0) && (flags & RequestFlagIgnoreFloodWait) == 0 &&
                        event.text.find("STORY_SEND_FLOOD") == std::string::npos;
                if (retry && event.text.find("FLOOD_PREMIUM_WAIT_") != std::string::npos && delegate != nullptr) {
                    delegate->onPremiumFloodWait(instanceNum, token, (request->connectionType & ConnectionTypeUpload) != 0);
                }
            } else {
                retry = retryServerErrors;
            }
            if (LOGS_ENABLED) DEBUG_D("account%d: engine request %" PRIu64 " token %d %d %s: %s", instanceNum, event.requestId, token, event.code, event.text.c_str(), retry ? "retry" : "fail");
            if (retry && std::find(engine->retryingChained.begin(), engine->retryingChained.end(), event.requestId) == engine->retryingChained.end()) {
                engine->retryingChained.push_back(event.requestId);
            }
            mt_session_decide_retry(mtEngine, session.handle, event.requestId, (uint8_t) retry);
            return;
        }
        case MTEventKindVerificationRequired:
            if (event.code == MTVerificationKindRecaptcha && delegate != nullptr && request->captchaCheckGeneration < MAX_CAPTCHA_CHECKS) {
                request->awaitingIntegrityCheck = false;
                request->awaitingCaptchaCheck = true;
                request->captchaCheckGeneration++;
                if (LOGS_ENABLED) DEBUG_D("account%d: engine request %" PRIu64 " needs a captcha (%s), generation %d", instanceNum, event.requestId, event.text.c_str(), request->captchaCheckGeneration);
                delegate->onCaptchaCheck(instanceNum, token, request->captchaCheckGeneration, event.text, event.text2);
            } else {
                mt_session_fail_request(mtEngine, session.handle, event.requestId, 403, engineString(event.code == MTVerificationKindRecaptcha ? "RECAPTCHA_CHECK_FAILED" : "APNS_VERIFY_UNSUPPORTED"));
            }
            return;
        default:
            break;
    }

    engine->requests.erase(mapped);
    engine->retryingChained.erase(std::remove(engine->retryingChained.begin(), engine->retryingChained.end(), event.requestId), engine->retryingChained.end());
    if (engine->lastInvokeAfterRequest == event.requestId) {
        engine->lastInvokeAfterRequest = 0;
    }
    request->engineRequestId = 0;
    request->engineSession = 0;
    request->awaitingCaptchaCheck = false;

    Datacenter *datacenter = getDatacenterWithId(session.datacenterId);
    if (datacenter == nullptr) {
        return;
    }
    // The answer's server time in ms, as tgnet takes it from the answer's msg_id (Java reads it as server time, e.g.
    // BroadcastNetwork): the engine's response_time is that (the local time only for a request it refused itself).
    auto timeMessage = (int64_t) (event.value1 * 1000);

    std::unique_ptr<TLObject> result;
    NativeByteBuffer *data = nullptr;
    if (event.kind == MTEventKindCompleted) {
        size_t length = event.payloadLength();
        request->messageId = event.integer1;
        if (length >= 4) {
            data = new NativeByteBuffer((uint8_t *) event.payloadData(), (uint32_t) length);
            result.reset(TLdeserialize(request->rawRequest, (uint32_t) length, data));
        }
        if (LOGS_ENABLED) DEBUG_D("account%d: engine request %" PRIu64 " token %d completed, %u bytes%s", instanceNum, event.requestId, token, (uint32_t) length, result == nullptr ? " (unparsed)" : "");
    } else {
        if (LOGS_ENABLED) DEBUG_E("account%d: engine request %" PRIu64 " token %d - %s failed %d: %s", instanceNum, event.requestId, token, typeid(*request->rawRequest).name(), event.code, event.text.c_str());
        if (event.code == 500 && event.text == "TEMP_KEY_ROTATED") {
            // The engine dropped a temporary key with the request on it: it goes again at once under the new key.
            request->minStartTime = 0;
            processRequestQueue(0, 0);
            return;
        }
        if (isEngineTerminalError(event.text)) {
            TL_error error;
            error.code = event.code;
            error.text = event.text;
            int32_t dcId = request->datacenterId != DEFAULT_DATACENTER_ID ? request->datacenterId : currentDatacenterId;
            request->onComplete(nullptr, &error, currentNetworkType, timeMessage, 0, dcId);
            request->completed = true;
            removeRequestFromGuid(token);
            runningRequests.erase(iter);
            processRequestQueue(0, 0);
            return;
        }
        if (event.code == 303) {
            uint32_t migrateTo = parseMigrateError(event.text);
            if (migrateTo != DEFAULT_DATACENTER_ID && acceptsMigrateError(session.datacenterId, migrateTo)) {
                // The request stays: it goes to the new home datacenter once the move is done.
                moveToDatacenter(migrateTo);
                processRequestQueue(0, 0);
                return;
            }
        }
        auto error = new TL_rpc_error();
        error->error_code = event.code;
        error->error_message = event.text;
        result.reset(error);
    }

    uint32_t retryRequestsFromDatacenter = DEFAULT_DATACENTER_ID - 1;
    uint32_t retryRequestsConnections = 0;
    if (processRequestResult(request, result, datacenter, session.media, currentNetworkType, timeMessage, retryRequestsFromDatacenter, retryRequestsConnections)) {
        runningRequests.erase(iter);
    }
    result.reset();
    delete data;
    processRequestQueue(0, 0);
}
