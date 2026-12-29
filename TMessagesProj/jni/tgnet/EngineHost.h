/*
 * This is the source code of tgnet library v. 1.1
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 */

#ifndef ENGINEHOST_H
#define ENGINEHOST_H

#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include "mtproto_engine/mtproto_engine.h"
#include "ProxyCheckInfo.h"

class Config;

// The Rust MTProto engine (jni/mtproto-engine) as tgnet's second backend. ConnectionsManager keeps its own request
// queue, datacenter table, keys and error policy; in engine mode every session (one per datacenter and connection
// type, as tgnet's Connection objects) runs inside the engine instead, and tgnet's own sockets, handshakes and
// containers are never created. See ConnectionsManagerEngine.cpp.

// One engine event, copied on the engine's reactor thread and handled on the owning account's network thread.
struct EngineEvent {
    int32_t kind = 0;
    uint64_t requestId = 0;
    int32_t code = 0;
    uint32_t flags = 0;
    std::string text;
    std::string text2;
    MTBuffer *payload = nullptr;
    double value1 = 0;
    double value2 = 0;
    int64_t integer1 = 0;
    int64_t integer2 = 0;
    std::vector<MTSaltEntry> salts;

    ~EngineEvent();
    const uint8_t *payloadData() const;
    size_t payloadLength() const;
};

class EngineHost {

public:
    // The process-wide engine; null when it could not start or its ABI is not the one the header describes.
    static EngineHost *getInstance();

    MTEngine *engine() { return mtEngine; }
    // Registers the session to the account before the engine can report on it.
    uint64_t createSession(int32_t instanceNum, const MTSessionSetup &setup);
    void destroySession(uint64_t session);
    uint64_t nextRequestId();
    // Network availability and type for the whole engine: every account reports the same change, applied once.
    void setNetwork(bool available, int32_t type);

private:
    EngineHost();
    static void onEvent(void *context, MTSessionHandle session, const MTEvent *event);
    static void onLog(void *context, int32_t level, MTString message);

    MTEngine *mtEngine = nullptr;
    std::recursive_mutex mutex;
    std::unordered_map<uint64_t, int32_t> owners;
    bool networkKnown = false;
    bool networkAvailable = false;
    int32_t networkType = -1;
};

// A temporary key one session made and the server bound to the datacenter's permanent key, given to the other
// sessions of its address class (datacenter, media or not) instead of a key exchange and bind of their own.
struct EngineTemporaryKey {
    std::vector<uint8_t> key;
    int64_t keyId = 0;
    // Server time.
    int32_t expiresAt = 0;
    int64_t boundTo = 0;
    std::vector<MTSaltEntry> salts;
};

// What one account keeps about its engine sessions (ConnectionsManager::engine).
struct EngineSession {
    uint64_t handle = 0;
    uint32_t datacenterId = 0;
    uint32_t connectionType = 0;
    bool main = false;
    bool media = false;
    bool keyMaker = false;
    int64_t permanentKeyId = 0;
    bool skipNextUpdatesTooLong = false;
    bool paused = false;
    // The temporary key the session talks under, and one it made that is not bound yet.
    int64_t temporaryKeyId = 0;
    std::vector<uint8_t> madeTemporaryKey;
    int32_t madeTemporaryKeyExpiresAt = 0;
    std::vector<MTSaltEntry> salts;
    // Key exchanges in a row that got no answer, and when the next one is not to wait any longer; 0: the engine's own time is short enough
    int32_t keySilences = 0;
    int64_t keyAgainAt = 0;
    // The address list the session was given ("host:port"), for AddressResult's index.
    std::vector<std::string> addresses;
    // The long answer that is arriving (MTEventKindProgress): the engine's request id, and its bytes in all
    uint64_t arriving = 0;
    int64_t arrivingBytes = 0;
    // What the connection there is has received, as far as the engine has told (it does so every two seconds)
    int64_t received = 0;
    // What the engine has been told: an online main session's connection is asked every two seconds, and given up after five
    bool online = false;
    // engineSpare: when something last came, since when requests wait for their answers, and how many connections in a row have fallen silent with next
    // to nothing received
    int64_t heardAt = 0;
    int64_t waitsSince = 0;
    int32_t connectedInVain = 0;
    // When this connection began, as far as the last one's end tells it
    int64_t since = 0;
    // engineConnectionType: a session beside the main one; whether it has a connection, and whether anything has been asked over that
    bool aside = false;
    bool connected = false;
    bool used = false;
    // engineLine: when this connection was there, and how many bytes a second it has brought
    int64_t connectedAt = 0;
    int32_t speed = 0;
    // engineBeginAnew: whether this connection has brought anything whole that was new, and how many in a row have not, though they brought a good deal
    bool brought = false;
    int32_t broughtNothing = 0;
};

// A proxy check: a short-lived session through the proxy that sends one help.getConfig, and then the check's further questions.
struct EngineProxyCheck {
    std::unique_ptr<ProxyCheckInfo> info;
    int64_t startTime = 0;
    uint32_t datacenterId = 0;
    // Connections the proxy refused, or answered as something else than an MTProxy with its secret
    int32_t refusals = 0;
};

struct EngineState {
    // (datacenter id << 32 | connection type with its number) -> session; a datacenter's permanent-key maker has the
    // type 0xffffffff
    std::map<uint64_t, EngineSession> sessions;
    std::map<uint64_t, uint64_t> keysByHandle;
    // engine request id -> request token
    std::map<uint64_t, int32_t> requests;
    uint64_t lastInvokeAfterRequest = 0;
    uint64_t lastInvokeAfterSession = 0;
    // (datacenter id << 1 | media) -> the address ("host:port") a session of the class last connected to; new sessions
    // try it first (tgnet's Connection likewise keeps to the protocol that worked)
    std::map<uint64_t, std::string> workingAddresses;
    // (datacenter id << 1 | media) -> the shared temporary key of that address class
    std::map<uint64_t, EngineTemporaryKey> temporaryKeys;
    // (datacenter id << 1 | media) -> when a session of the class began making a temporary key (monotonic ms), and
    // that session's handle
    std::map<uint64_t, std::pair<int64_t, uint64_t>> temporaryKeysPending;
    // Chained (invokeAfter) requests the engine holds for a retry tgnet decided on: new chained requests wait until
    // they are answered, since the engine chains only to a request on the wire
    std::vector<uint64_t> retryingChained;
    // session handle -> proxy check
    std::map<uint64_t, EngineProxyCheck> proxyChecks;
    // With tgnet's own connections: the permanent key that proxies are checked with before there is one (its datacenter, the
    // time difference its exchange measured)
    std::string checksKey;
    uint32_t checksKeyDatacenterId = 0;
    double checksTimeDifference = 0;
    // CDN datacenter id -> its RSA key (help.getCdnConfig), for its permanent key's exchange
    std::map<int32_t, std::string> cdnKeys;
    bool loadingCdnKeys = false;
    int64_t lastCdnKeysRequest = 0;
    // tgnet_engine.dat: the shared temporary keys, kept across launches (ConnectionsManagerEngine.cpp)
    Config *temporaryKeysFile = nullptr;
    // Permanent key ids the server refused (PermanentKeyInvalid), handled once.
    std::vector<int64_t> refusedPermanentKeys;
    bool online = true;
    bool paused = false;
    // engineLine: the main session's last pings over this network and proxy (ms), and how many bytes a second the last connections that had something to bring have brought
    std::deque<int32_t> pings;
    std::deque<int32_t> speeds;
    // Connections of the sessions beside it that brought nothing, in a row, while it had one, and when that was (engineConnectionType)
    int32_t asideInVain = 0;
    int64_t asideInVainAt = 0;
    // datacenter id -> when the key maker made its permanent key (monotonic ms)
    std::map<uint32_t, int64_t> permanentKeysMadeAt;
    // Since when the main session has been trying to connect with the network up (monotonic ms, 0: connected or
    // not trying), for tgnet's backup address request (engineCheckReachability)
    int64_t connectingSince = 0;
    // The main session's last ConnectionState flags (kept while tgnet sleeps, shown on wake), -1 none
    int64_t mainStateFlags = -1;
    // When an update last woke tgnet from its sleep (monotonic ms), engineSessionSleeps.
    int64_t lastUpdateWake = 0;
    // When connections of the main session fell silent lately, and whether the packets are therefore used sparingly (engineNoteSilence);
    // when the main session last heard from the server or asked for a sign of life (all monotonic ms)
    std::vector<int64_t> silences;
    bool sparing = false;
    // What each of the last connections through this proxy had received when it ended (engineAnswerCutOff)
    std::deque<int64_t> carried;
    // Pieces of files that are larger than need be do not arrive (engineAnswerCutOff)
    bool smallPieces = false;
    // The main session that waits with its next connection (engineHoldForPages), since when, and since when it is decided what becomes of the page
    uint64_t heldSession = 0;
    int64_t heldSince = 0;
    int64_t decidedAt = 0;
    int64_t lastSignOfLife = 0;
};

#endif
