package org.telegram.utils.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.AddressRace;
import org.telegram.utils.proxy.lists.CheckAnswer;
import org.telegram.utils.proxy.lists.DnsMessage;
import org.telegram.utils.proxy.lists.HostBook;
import org.telegram.utils.proxy.lists.SecureServers;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Proxies that have a name instead of an address (Proxy Lists, SPEC §5.6): two thirds of those that are published.
 * <ul>
 *   <li>Where the network filters, its DNS lies about them. tgnet asked Google's DNS over HTTPS first, but through
 *   www.google.com/resolve, which no longer exists, and its MTProto engine asks only the phone's DNS. Here both are asked, the
 *   phone's and secure DNS, whichever of its servers this network lets through; the user may choose one.</li>
 *   <li>Many names have several addresses, because networks block addresses one by one. A check tries the next one while the
 *   last is silent ({@link AddressRace}), and the one that answers is what tgnet connects to, on this network, from then on.</li>
 *   <li>An address that has worked is kept for a week, for a time when no DNS answers.</li>
 * </ul>
 * An address needs no trust: the proxy proves itself with its secret, and Telegram behind it with its key. The state is the UI
 * thread's, but for the book, which tgnet's start reads as well.
 */
public final class ProxyHosts implements NotificationCenter.NotificationCenterDelegate {

    /** Who names the addresses. */
    public static final int DNS_AUTOMATIC = 0, DNS_NETWORK = 1, DNS_CLOUDFLARE = 2, DNS_GOOGLE = 3, DNS_CUSTOM = 4;

    /**
     * By address: where names are filtered, the names of the DNS servers are the first to go. Of seven Iranian home and mobile networks
     * (December 2026) 162.159.36.1, which is Cloudflare's as well, answered on all, 45.11.45.11 (DNS.SB) too, 1.1.1.1 on four or five, and
     * Google's on none; on an eighth network, of a data center, all of these did but for 1.1.1.1. AdGuard's here is the one that filters nothing.
     * One company's servers may be blocked together, so the next one is always another's (REVIEW R262).
     */
    private static final String[] CLOUDFLARE = {"https://162.159.36.1/dns-query", "https://1.1.1.1/dns-query", "https://162.159.46.1/dns-query", "https://cloudflare-dns.com/dns-query"};
    private static final String[] GOOGLE = {"https://8.8.8.8/dns-query", "https://8.8.4.4/dns-query", "https://dns.google/dns-query"};
    private static final String[] AUTOMATIC = {"https://162.159.36.1/dns-query", "https://45.11.45.11/dns-query", "https://94.140.14.140/dns-query",
            "https://8.8.8.8/dns-query", "https://208.67.222.222/dns-query", "https://1.1.1.1/dns-query"};

    /** The time a check has: a little more than tgnet's own 10 s, so that an answer in the last moment counts here as well. */
    private static final long CHECK_MS = 10_500;
    private static final int CONNECT_MS = 2_000, READ_MS = 2_500;
    /**
     * A question that has waited for so long may have been asked in an outage, and be lost: whoever comes now asks again. (A check that
     * began right after an outage waited for the answer to a question from before its end, and a working proxy was stored as dead.)
     */
    private static final long ASK_AGAIN_MS = 2_000;
    /** A check that has no address yet asks DNS again after so long: the network may have come back since the first time. */
    private static final long NO_ADDRESS_MS = 3_000;
    /** Where no secure server answers though the network works, none is asked for so long, but about names of which the phone's DNS has no address. */
    private static final long SECURE_AGAIN_MS = 3 * 60_000L;
    /** A connection that has held for so long worked: when it is lost, something has changed. */
    private static final long HELD_MS = 30_000;
    /** tgnet has been after the proxy in use for so long, at an address that had worked: is there another one? */
    private static final long LOOK_AFTER_MS = 4_000;
    /** After another proxy has been chosen "connected" may be said of the last one for so long. */
    private static final long SWITCH_MS = 5_000;
    /** Or it has none, and asks the phone's DNS alone. A moment, for the check that begins when a proxy is chosen: the same one does. */
    private static final long LOOK_FIRST_MS = 500;
    /** And again after so long, then after twice as long each time, while nothing changes. */
    private static final long LOOK_AGAIN_MS = 10_000, LOOK_SELDOM_MS = 2 * 60_000L;
    private static final long SAVE_DELAY_MS = 3_000;
    private static final int MAX_ANSWER = 16 * 1024;
    private static final long NEVER = Long.MIN_VALUE / 4;

    public interface CheckDelegate {
        /**
         * @param time    the answer's time in ms, or -1
         * @param beganAt when the exchange that answered had begun (elapsed): before that, DNS and other addresses were waited for
         */
        void run(long time, long beganAt);
    }

    private static volatile ProxyHosts instance;

    public static ProxyHosts getInstance() {
        ProxyHosts local = instance;
        if (local == null) {
            synchronized (ProxyHosts.class) {
                local = instance;
                if (local == null) {
                    instance = local = new ProxyHosts();
                }
            }
        }
        return local;
    }

    /** Whether tgnet needs DNS for this proxy. (A WEB proxy is opened by its page.) */
    public static boolean hasName(ProxySettings settings) {
        return settings != null && settings.getType() != ProxySettings.Type.WEB && HostBook.isName(settings.getAddress());
    }

    /** Whether the proxy has a name, and nobody has said yet what its address is: then nobody can have asked it anything. */
    public boolean isUnknown(ProxySettings settings) {
        synchronized (book) {
            return hasName(settings) && book.order(settings.getAddress(), network(), now()).isEmpty();
        }
    }

    /** The book is saved, so its times are wall-clock ones; while the app runs, they follow the clock that nobody sets. */
    private final long wallAtBoot = System.currentTimeMillis() - SystemClock.elapsedRealtime();
    // Guarded by itself.
    private final HostBook book;
    private boolean savePending;
    /** The questions that wait for an answer: who wants to hear of each. */
    private final Map<String, Question> questions = new HashMap<>();
    /**
     * The last question that no secure server has answered: when it was asked, and when that was known (elapsed; NEVER: there is none).
     * If a proxy has answered since it was asked, the network works, and it is the servers that are blocked; else it may have been
     * an outage, and says nothing.
     */
    private long unansweredFrom, unansweredAt = NEVER;
    private long lastWorkedAt = NEVER;
    private int askedOn = -1; // the kind of network that this is about
    private boolean slowLink; // the last check said so

    /** Who answers. They take their time on threads of their own, and call back on the UI thread. */
    interface Dns {
        /** @param done the addresses; none: there is no such name, or no answer */
        void phone(String host, Utilities.Callback<List<String>> done);

        /**
         * The first of the servers that answers. An empty list: there is no such name; {@link SecureServers#NOT_ASKED}: nobody was asked.
         * @param slowLink the next server waits longer for its turn
         */
        void secure(String host, String[] servers, boolean slowLink, Utilities.Callback<List<String>> done);

        /** This server alone, and at once. */
        void one(String host, String server, Utilities.Callback<List<String>> done);

        /** Another network, or another choice of the user: which server answered last says nothing any more. */
        void forget();
    }

    static Dns dns = new Resolver(); // tests put their own here

    /** The proxy in use, if it has a name, and the address tgnet has been given for it ("": none, it asks the phone's DNS). */
    private String usedHost;
    private String usedAddress = "";
    /** It has just been chosen: "connected" is still said of the one before. */
    private boolean switching;
    private long chosenAt;
    private long connectedAt = NEVER;
    private boolean looking, lookScheduled;
    private long lookWaitMs; // until the next look; 0: the first one since something changed
    private final Runnable look = () -> {
        lookScheduled = false;
        lookForAddress();
    };

    private ProxyHosts() {
        book = HostBook.load(preferences().getString("worked", null), now());
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
                NotificationCenter.getInstance(i).addObserver(this, NotificationCenter.didUpdateConnectionState);
            }
            onConnectionState();
        });
    }

    private static SharedPreferences preferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("proxy_hosts", Context.MODE_PRIVATE);
    }

    private long now() {
        return wallAtBoot + SystemClock.elapsedRealtime();
    }

    private static int network() {
        return ApplicationLoader.getAutodownloadNetworkType();
    }

    // ---- the user's choice

    public static int dns() {
        final int dns = MessagesController.getGlobalMainSettings().getInt("proxy_dns", DNS_AUTOMATIC);
        return dns < DNS_AUTOMATIC || dns > DNS_CUSTOM ? DNS_AUTOMATIC : dns;
    }

    /** The server of {@link #DNS_CUSTOM}: the address of a DNS over HTTPS service. */
    public static String customServer() {
        return MessagesController.getGlobalMainSettings().getString("proxy_dns_server", "");
    }

    /** @param server for {@link #DNS_CUSTOM}, else null: the last one is remembered */
    public void setDns(int dns, String server) {
        final SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit().putInt("proxy_dns", dns);
        if (server != null) {
            editor.putString("proxy_dns_server", server);
        }
        editor.apply();
        ProxyHosts.dns.forget();
        unansweredAt = NEVER;
        if (usedHost != null && !connected()) {
            lookAnew();
        }
    }

    /** What the user types as a server: "dns.example.org", or its whole address. Null: that is none. */
    public static String serverFrom(String text) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty() || s.indexOf(' ') >= 0) {
            return null;
        }
        if (!s.contains("://")) {
            s = "https://" + s;
        }
        try {
            final URL url = new URL(s);
            if (!"https".equals(url.getProtocol()) || TextUtils.isEmpty(url.getHost()) || url.getUserInfo() != null || url.getQuery() != null || url.getRef() != null) {
                return null;
            }
            return TextUtils.isEmpty(url.getPath()) || "/".equals(url.getPath()) ? "https://" + url.getAuthority() + "/dns-query" : s;
        } catch (Exception e) {
            return null;
        }
    }

    /** Asks a server for a name that everybody knows. @param done on the UI thread: whether it has answered */
    public void tryServer(String server, Utilities.Callback<Boolean> done) {
        dns.one("telegram.org", server, ips -> done.run(ips != null && !ips.isEmpty()));
    }

    private static String[] servers(int dns) {
        switch (dns) {
            case DNS_NETWORK:
                return new String[0];
            case DNS_CLOUDFLARE:
                return CLOUDFLARE;
            case DNS_GOOGLE:
                return GOOGLE;
            case DNS_CUSTOM:
                return TextUtils.isEmpty(customServer()) ? AUTOMATIC : new String[]{customServer()};
            default:
                return AUTOMATIC;
        }
    }

    // ---- DNS

    private static final class Question {
        final List<Answered> waiting = new ArrayList<>();
        final long askedAt = SystemClock.elapsedRealtime();
        int left;
    }

    private interface Answered {
        /**
         * @param last nobody else will answer
         * @param none secure DNS says that there is no such name
         */
        void run(boolean last, boolean none);
    }

    /** Asks everybody the user's choice allows; everyone who wants to hear of it does so at each answer. On the UI thread. */
    private void ask(String host, Answered answered) {
        final Question asked = questions.get(host);
        if (asked != null && SystemClock.elapsedRealtime() - asked.askedAt < ASK_AGAIN_MS) {
            asked.waiting.add(answered);
            return;
        }
        final int dns = dns();
        final int network = network();
        if (network != askedOn) {
            askedOn = network;
            ProxyHosts.dns.forget();
            unansweredAt = NEVER;
        }
        final String[] all = servers(dns), servers = secureIsBlocked() ? new String[0] : all;
        // The phone's DNS is left out only where the user has chosen another one, and that one can be asked.
        final boolean askPhone = dns == DNS_AUTOMATIC || servers.length == 0;
        final Question q = new Question();
        q.waiting.add(answered);
        q.left = (askPhone ? 1 : 0) + (servers.length > 0 ? 1 : 0);
        questions.put(host, q);
        if (askPhone) {
            ProxyHosts.dns.phone(host, ips -> {
                // It has no address, or the filter's own: nobody but secure DNS can help, though it was silent a minute ago (REVIEW R262: one question
                // without an answer, in the middle of a hundred, and for three minutes all proxies whose names are filtered were "Unavailable").
                if (servers.length == 0 && all.length > 0 && !HostBook.isUseful(ips)) {
                    q.left++;
                    ProxyHosts.dns.secure(host, all, slowLink, more -> onNamed(host, q, more, true));
                }
                onNamed(host, q, ips, false);
            });
        }
        if (servers.length > 0) {
            ProxyHosts.dns.secure(host, servers, slowLink, ips -> onNamed(host, q, ips, true));
        }
    }

    /** Whether DNS has named the host's addresses a short while ago: the one that counts, by the user's choice. On the UI thread. */
    private boolean fresh(String host) {
        synchronized (book) {
            return book.isFresh(host, dns() != DNS_NETWORK && !secureIsBlocked(), now());
        }
    }

    /** No secure server answers on this network, though it works: the last try has shown it. On the UI thread. */
    private boolean secureIsBlocked() {
        return unansweredAt != NEVER && lastWorkedAt >= unansweredFrom && SystemClock.elapsedRealtime() - unansweredAt < SECURE_AGAIN_MS;
    }

    private void onNamed(String host, Question q, List<String> ips, boolean secure) {
        if (ips != null && !ips.isEmpty()) {
            final int known;
            synchronized (book) {
                book.named(host, ips, secure, now());
                known = book.order(host, network(), now()).size();
            }
            FileLog.d("proxy names: " + tag(host) + " has " + ips.size() + " addresses, says " + (secure ? "secure DNS" : "the network's DNS") + (HostBook.isUseful(ips) ? "" : ": a filter's") + "; " + known + " known");
            if (secure) {
                scheduleSave();
            }
            if (host.equals(usedHost) && usedAddress.isEmpty() && known > 0) {
                // tgnet has nothing but the phone's DNS, which may lie; whether the proxy answers there it finds out as quickly as a check does (REVIEW R262)
                goTo(host, addressNow(host), true);
            }
        }
        if (secure && ips != SecureServers.NOT_ASKED) {
            if (ips != null) {
                unansweredAt = NEVER;
            } else {
                unansweredFrom = q.askedAt;
                unansweredAt = SystemClock.elapsedRealtime();
            }
        }
        final boolean last = --q.left <= 0;
        if (last) {
            questions.remove(host);
        }
        for (Answered a : new ArrayList<>(q.waiting)) {
            a.run(last, secure && ips != null && ips != SecureServers.NOT_ASKED && ips.isEmpty());
        }
    }

    // ---- a check

    /**
     * Checks a proxy that has a name: at each of its addresses, until one answers. On the UI thread, and so is the answer.
     * @param slowLink the link carries few checks at once: the next address waits longer for its turn
     * @param questions so many have to be answered at one address; the delegate gets a {@link CheckAnswer}
     * @param timeoutMs how long the first answer of an address may take; 0: as long as the native client waits
     */
    public void check(int account, ProxySettings settings, boolean slowLink, int questions, int timeoutMs, CheckDelegate delegate) {
        this.slowLink = slowLink;
        new Check(account, settings, questions, timeoutMs, delegate).begin(slowLink ? AddressRace.NEXT_SLOW_MS : AddressRace.NEXT_MS);
    }

    /** Those that run. */
    private final List<Check> checks = new ArrayList<>();

    private final class Check {
        final int account;
        final ProxySettings settings;
        final int questions, timeoutMs;
        final CheckDelegate delegate;
        final String host;
        final int network = network();
        long brokeOff = -1; // no address answered every question: what the best of them said
        final Map<String, Long> startedAt = new HashMap<>();
        final List<String> refused = new ArrayList<>();
        final Runnable step = this::step;
        AddressRace race;
        boolean over, askingAgain;

        Check(int account, ProxySettings settings, int questions, int timeoutMs, CheckDelegate delegate) {
            this.account = account;
            this.settings = settings;
            this.questions = questions;
            this.timeoutMs = timeoutMs;
            this.delegate = delegate;
            this.host = settings.getAddress();
        }

        List<String> known() {
            synchronized (book) {
                return book.order(host, network, now());
            }
        }

        void begin(long nextMs) {
            final boolean fresh = fresh(host);
            race = new AddressRace(known(), !fresh, nextMs, CHECK_MS, CheckAnswer.FURTHER_MS, SystemClock.elapsedRealtime());
            checks.add(this);
            if (!fresh) {
                askDns();
            }
            step();
        }

        private void askDns() {
            final long askedAt = SystemClock.elapsedRealtime();
            ask(host, (last, none) -> {
                if (over) {
                    return;
                }
                final List<String> known = known();
                race.add(known);
                // That DNS is silent says nothing about the proxy, but that the network may be down: then the check takes its whole time,
                // as one of a silent proxy does. By its end Telegram has noticed the outage, too (REVIEW R216).
                if (none || last && !known.isEmpty()) {
                    race.noMore();
                } else if (known.isEmpty() && !askingAgain) {
                    askingAgain = true;
                    AndroidUtilities.runOnUIThread(() -> {
                        askingAgain = false;
                        if (!over && known().isEmpty()) {
                            askDns();
                        }
                    }, Math.max(0, askedAt + NO_ADDRESS_MS - SystemClock.elapsedRealtime()));
                }
                step();
            });
        }

        void step() {
            if (over) {
                return;
            }
            AndroidUtilities.cancelRunOnUIThread(step);
            final long now = SystemClock.elapsedRealtime();
            for (String ip : race.start(now)) {
                startedAt.put(ip, now);
                ConnectionsManager.getInstance(account).checkProxyAt(settings, ip, questions, (int) (timeoutMs > 0 ? Math.min(timeoutMs, race.leftMs(now)) : race.leftMs(now)), time -> AndroidUtilities.runOnUIThread(() -> onAnswer(ip, time)));
            }
            if (race.isLost(now)) {
                end(brokeOff, now);
            } else {
                AndroidUtilities.runOnUIThread(step, Math.max(20, race.lookAgainAt() - now));
            }
        }

        void onAnswer(String ip, long time) {
            if (time >= 0) {
                noteWorked(host, ip, network); // also when the check is over: the next one begins with it
                goTo(host, ip, false);
            }
            if (over) {
                return;
            }
            if (time < 0) {
                if (CheckAnswer.answered(time) > CheckAnswer.answered(brokeOff)) {
                    brokeOff = time;
                }
                refused.add(ip);
                race.failed(ip);
                step();
                return;
            }
            // Another address was silent, or refused, while this one answered.
            final long began = startedAt.get(ip);
            synchronized (book) {
                for (Map.Entry<String, Long> e : startedAt.entrySet()) {
                    if (e.getValue() < began || refused.contains(e.getKey())) {
                        book.failed(host, e.getKey(), network, now());
                    }
                }
            }
            end(time, began);
        }

        void end(long time, long began) {
            over = true;
            checks.remove(this);
            AndroidUtilities.cancelRunOnUIThread(step);
            if (time < 0) {
                synchronized (book) {
                    for (String ip : startedAt.keySet()) {
                        book.inVain(host, ip, network); // the next check begins with the others
                    }
                }
            }
            if (startedAt.size() > 1 || time < 0) {
                FileLog.d("proxy names: " + tag(host) + (time < 0 ? " does not answer" : " answers") + ", " + startedAt.size() + " addresses asked");
            }
            AndroidUtilities.runOnUIThread(() -> delegate.run(time, began)); // never on the caller's stack
        }
    }

    private void noteWorked(String host, String ip, int network) {
        lastWorkedAt = SystemClock.elapsedRealtime();
        synchronized (book) {
            book.worked(host, ip, network, now());
        }
        scheduleSave();
    }

    private void scheduleSave() {
        if (!savePending) {
            savePending = true;
            AndroidUtilities.runOnUIThread(() -> {
                savePending = false;
                final String saved;
                synchronized (book) {
                    saved = book.save();
                }
                preferences().edit().putString("worked", saved).apply();
            }, SAVE_DELAY_MS);
        }
    }

    // ---- the proxy in use

    /**
     * tgnet is about to be given this proxy (null: none).
     * @return the address for its name, "" if none is known: tgnet then asks the phone's DNS, while it is looked for here
     */
    public String use(ProxySettings settings) {
        final String host = hasName(settings) ? settings.getAddress() : null;
        final List<String> known;
        synchronized (book) {
            known = host == null ? Collections.emptyList() : book.order(host, network(), now());
        }
        final String address = known.isEmpty() ? "" : known.get(0);
        AndroidUtilities.runOnUIThread(() -> {
            switching |= !TextUtils.equals(host, usedHost) || !address.equals(usedAddress); // each account calls it at the app's start
            chosenAt = SystemClock.elapsedRealtime();
            usedHost = host;
            usedAddress = address;
            attempts = 0;
            connectedAt = NEVER;
            lookAnew();
        });
        return address;
    }

    /** tgnet's own connection asks for the address of a name, at every attempt; it takes IPv4 only. "": there is none. */
    public void addressOf(String host, Utilities.Callback<String> done) {
        AndroidUtilities.runOnUIThread(() -> {
            final List<String> known = ipv4(host);
            if (!known.isEmpty()) {
                done.run(known.get(attempt(host) % known.size()));
                return;
            }
            final boolean[] told = {false};
            ask(host, (last, none) -> {
                final List<String> named = ipv4(host);
                if (!told[0] && (last || !named.isEmpty())) {
                    told[0] = true;
                    done.run(named.isEmpty() ? "" : named.get(0));
                }
            });
        });
    }

    private List<String> ipv4(String host) {
        final List<String> out;
        synchronized (book) {
            out = book.order(host, network(), now());
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            if (out.get(i).indexOf(':') >= 0) {
                out.remove(i);
            }
        }
        return out;
    }

    /** While nothing gets through, each attempt of tgnet's own connection goes to the next address. */
    private int attempts;

    private int attempt(String host) {
        return host.equals(usedHost) && !connected() ? attempts++ : 0;
    }

    private static boolean connected() {
        final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didUpdateConnectionState && account == UserConfig.selectedAccount) {
            onConnectionState();
        }
    }

    private void onConnectionState() {
        if (usedHost == null) {
            cancelLook();
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (connected()) {
            if (switching) {
                return;
            }
            if (connectedAt == NEVER) {
                connectedAt = now;
            }
            attempts = 0;
            cancelLook();
            if (!usedAddress.isEmpty()) {
                noteWorked(usedHost, usedAddress, network());
            }
            return;
        }
        switching = false;
        final boolean away = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState() == ConnectionsManager.ConnectionStateWaitingForNetwork;
        if (connectedAt != NEVER && now - connectedAt >= HELD_MS || away) {
            lookWaitMs = 0;
            cancelLook(); // the next one may be two minutes away
        }
        connectedAt = NEVER;
        if (!looking && !lookScheduled) {
            scheduleLook();
        }
    }

    /** Another proxy, another DNS, or the user is back: what was in vain before says nothing. */
    private void lookAnew() {
        lookWaitMs = 0;
        cancelLook();
        onConnectionState();
    }

    private void cancelLook() {
        lookScheduled = false;
        AndroidUtilities.cancelRunOnUIThread(look);
    }

    private void scheduleLook() {
        cancelLook();
        lookScheduled = true;
        AndroidUtilities.runOnUIThread(look, lookWaitMs > 0 ? lookWaitMs : usedAddress.isEmpty() ? LOOK_FIRST_MS : LOOK_AFTER_MS);
    }

    /** In vain: after twice as long each time, while nothing changes. */
    private void lookAgainLater() {
        waitLonger();
        scheduleLook();
    }

    private void waitLonger() {
        lookWaitMs = lookWaitMs == 0 ? LOOK_AGAIN_MS : Math.min(LOOK_SELDOM_MS, 2 * lookWaitMs);
    }

    /** tgnet does not get through to the proxy in use: does another one of its addresses answer? */
    private void lookForAddress() {
        final String host = usedHost;
        if (looking || host == null || connected() || !SharedConfig.isProxyEnabled() || !host.equals(SharedConfig.currentProxy.settings.getAddress())
                || ApplicationLoader.mainInterfacePaused || !ApplicationLoader.isNetworkOnline()) {
            return; // the next change of the connection's state asks again, and so does the app when it is back
        }
        final boolean noOther;
        synchronized (book) {
            noOther = !usedAddress.isEmpty() && fresh(host) && Collections.singletonList(usedAddress).equals(book.order(host, network(), now()));
        }
        if (noOther) {
            lookAgainLater(); // tgnet is at the only address there is; DNS is asked again when its answer is old
            return;
        }
        for (Check c : checks) {
            if (c.host.equals(host)) {
                lookAgainLater(); // somebody asks it now, at all of its addresses: a second time would only take the link's room
                return;
            }
        }
        looking = true;
        check(UserConfig.selectedAccount, SharedConfig.currentProxy.settings, false, CheckAnswer.QUESTIONS, 0, (time, beganAt) -> {
            looking = false;
            if (!host.equals(usedHost)) {
                onConnectionState();
                return;
            }
            if (!connected()) {
                lookAgainLater();
            } else {
                waitLonger(); // Telegram is connected again, for a moment or for good: a drop that comes soon is no news (REVIEW R250)
            }
        });
    }

    /** The proxy has answered at this address, whoever asked: if it is the one in use, and tgnet does not get through to it, it goes there. */
    private void goTo(String host, String ip, boolean first) {
        final boolean lasts = switching && SystemClock.elapsedRealtime() - chosenAt < SWITCH_MS;
        if (host.equals(usedHost) && !ip.equals(usedAddress) && (lasts || !connected())) {
            FileLog.d("proxy names: tgnet goes to " + (first ? "the first" : "another") + " address of " + tag(host));
            usedAddress = ip;
            ConnectionsManager.setProxyHostAddress(host, ip);
        }
    }

    /** The user is back in the app. */
    public void onAppResumed() {
        AndroidUtilities.runOnUIThread(this::lookAnew);
    }

    private String addressNow(String host) {
        synchronized (book) {
            return book.order(host, network(), now()).get(0);
        }
    }

    /** For the debug log: no name, no address. */
    private static String tag(String host) {
        return Integer.toHexString(host.hashCode());
    }

    /** The phone's DNS, and DNS over HTTPS (RFC 8484). */
    private static final class Resolver implements Dns {

        /** After so long nobody waits for the answer any more: the questions behind it come first. */
        private static final long LOST_MS = 10_000;
        /** So long a secure server may be silent before the next one is asked as well: on a slow link until it is given up. */
        private static final long NEXT_SERVER_MS = 600, NEXT_SERVER_SLOW_MS = CONNECT_MS;
        /** When none has answered, none is asked for so long; then for twice as long ... */
        private static final long PAUSE_MS = 3_000;
        /** The phone's DNS may hang for half a minute; that must not keep secure DNS waiting. */
        private final Executor phone = threads(16), secure = threads(8);
        private final SecureServers servers = new SecureServers(Resolver::answer, threads(AUTOMATIC.length * 2), PAUSE_MS);

        private static Executor threads(int n) {
            final ThreadPoolExecutor e = new ThreadPoolExecutor(n, n, 20, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            e.allowCoreThreadTimeOut(true);
            return e;
        }

        @Override
        public void phone(String host, Utilities.Callback<List<String>> done) {
            final long lostAt = SystemClock.elapsedRealtime() + LOST_MS;
            phone.execute(() -> {
                final List<String> ips = new ArrayList<>();
                try {
                    if (SystemClock.elapsedRealtime() < lostAt) {
                        for (InetAddress a : InetAddress.getAllByName(host)) {
                            final String ip = a.getHostAddress();
                            ips.add(ip.indexOf('%') < 0 ? ip : ip.substring(0, ip.indexOf('%')));
                        }
                    }
                } catch (Throwable e) {
                    FileLog.d("proxy names: the network's DNS has no address for " + tag(host));
                }
                AndroidUtilities.runOnUIThread(() -> done.run(ips));
            });
        }

        @Override
        public void secure(String host, String[] asked, boolean slowLink, Utilities.Callback<List<String>> done) {
            final long lostAt = SystemClock.elapsedRealtime() + LOST_MS;
            secure.execute(() -> {
                final List<String> ips = DnsMessage.question(host) == null ? Collections.emptyList() // DNS has no such names
                        : servers.ask(host, asked, lostAt - SystemClock.elapsedRealtime(), slowLink ? NEXT_SERVER_SLOW_MS : NEXT_SERVER_MS);
                AndroidUtilities.runOnUIThread(() -> done.run(ips));
            });
        }

        @Override
        public void one(String host, String server, Utilities.Callback<List<String>> done) {
            secure.execute(() -> {
                final List<String> ips = answer(server, host);
                AndroidUtilities.runOnUIThread(() -> done.run(ips));
            });
        }

        @Override
        public void forget() {
            servers.forget();
        }

        /** @return empty: DNS has no address; null: this server does not answer */
        private static List<String> answer(String server, String host) {
            return answer(server, DnsMessage.question(host));
        }

        private static List<String> answer(String server, byte[] question) {
            InputStream in = null;
            URLConnection connection = null;
            try {
                connection = new URL(server + "?dns=" + DnsMessage.parameter(question)).openConnection();
                connection.setConnectTimeout(CONNECT_MS);
                connection.setReadTimeout(READ_MS);
                connection.setRequestProperty("Accept", "application/dns-message");
                if (connection instanceof HttpURLConnection) {
                    ((HttpURLConnection) connection).setInstanceFollowRedirects(false);
                }
                in = connection.getInputStream();
                final ByteArrayOutputStream out = new ByteArrayOutputStream(256);
                final byte[] buffer = new byte[1024];
                for (int n = in.read(buffer); n >= 0 && out.size() <= MAX_ANSWER; n = in.read(buffer)) {
                    out.write(buffer, 0, n);
                }
                return DnsMessage.addresses(out.toByteArray());
            } catch (Throwable e) {
                FileLog.d("proxy names: " + server + ": " + e);
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close(); // the connection stays open for the next name
                    } catch (Throwable ignore) {

                    }
                } else if (connection instanceof HttpURLConnection) {
                    ((HttpURLConnection) connection).disconnect();
                }
            }
        }
    }
}
