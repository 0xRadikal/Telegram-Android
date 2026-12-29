package org.telegram.tgnet;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckAnswer;
import java.util.ArrayList;
import java.util.List;
public class ConnectionsManager {
    public final static int ConnectionStateConnecting = 1, ConnectionStateWaitingForNetwork = 2, ConnectionStateConnected = 3, ConnectionStateConnectingToProxy = 4, ConnectionStateUpdating = 5;
    private static final ConnectionsManager INSTANCE = new ConnectionsManager();
    public static int state = ConnectionStateConnected;
    public static ProxySettings lastSet; public static int sets;
    /** Runs when the app sets a proxy (a scenario scripts the new connection). */
    public static Runnable onSet;
    /** delay ms (negative: never answers) and result (ms, or -1) of a check of this proxy. */
    public interface Network { long delay(ProxySettings s); long result(ProxySettings s); }
    public static Network network;
    /** Runs the checks instead of network: a link that they share (SharedLink). */
    public interface Link { void check(ProxySettings s, RequestTimeDelegate d); }
    public static Link link;
    public static final List<String> checks = new ArrayList<>();
    public static ConnectionsManager getInstance(int num) { return INSTANCE; }
    public static final int RequestFlagFailOnServerErrors = 2;
    /** Telegram's answers to API requests (a scenario scripts them); every request is listed by its class name. */
    public interface Api { void answer(TLObject req, RequestDelegate d); }
    public static Api api;
    public static final List<String> requests = new ArrayList<>();
    public static final int RequestFlagNotHeldBack = 524288;
    public int sendRequest(TLObject req, RequestDelegate d, int flags) {
        if (session != null) return session.send(req, d);
        requests.add(req.getClass().getSimpleName());
        org.telegram.messenger.FileLog.d("    request " + req.getClass().getSimpleName());
        if (api != null) api.answer(req, d);
        return requests.size(); }
    /** A whole session with Telegram's server, instead of single answers (chats/SimChats). */
    public interface Session { int send(TLObject req, RequestDelegate d); void cancel(int token); }
    public static Session session;
    public int sendRequest(TLObject req, RequestDelegate d) { return sendRequest(req, d, 0); }
    public void cancelRequest(int token, boolean notifyServer) { session.cancel(token); }
    /** What the last connection had received when it ended; 0 once it has been asked. */
    public static long lastConnectionBytes;
    public long takeLastConnectionBytes() { final long b = lastConnectionBytes; lastConnectionBytes = 0; return b; }
    public int getConnectionState() { return state; }
    /** What the engine has been told: the name of the proxy in use, and the address for it. */
    public static String namedHost = "", namedAddress = "";
    public static void setProxyHostAddress(String host, String address) { namedHost = host; namedAddress = address; org.telegram.messenger.FileLog.d("    " + host + " is at " + address); }
    /** tgnet gets the address of a name with the proxy: at the app's start, when the user chooses one, and when auto-switch does. */
    public static void nameInUse(ProxySettings settings) {
        final boolean named = settings != null && settings.isValid() && ProxyHosts.hasName(settings);
        setProxyHostAddress(named ? settings.getAddress() : "", ProxyHosts.getInstance().use(named ? settings : null)); }
    public static void setProxySettings(boolean enabled, ProxySettings settings) {
        nameInUse(enabled ? settings : null);
        lastSet = settings; sets++; if (onSet != null) onSet.run(); }
    /** The proxies of the scenarios have names (a, b, ...), so each check goes through the app's ProxyHosts to one address, the one SimDns gives. */
    public long checkProxy(ProxySettings settings, RequestTimeDelegate d) { return checkProxy(settings, CheckAnswer.QUESTIONS, 0, a -> d.run(a < 0 ? -1 : CheckAnswer.ping(a))); }
    public long checkProxy(ProxySettings settings, int questions, int timeoutMs, RequestTimeDelegate d) {
        if (questions > CheckAnswer.QUESTIONS && settings.isValid()) { // only what a screen wants to know by itself comes this way: whether a connection lasts
            proofs.add(settings.getAddress());
            org.telegram.messenger.FileLog.d("    does the connection through " + settings.getAddress() + " last?");
            if (link != null) link.check(settings, result -> answer(settings, questions, 0, 0, result, d));
            else answer(settings, questions, 0, network.delay(settings), network.result(settings), d);
            return 0; }
        if (ProxyHosts.hasName(settings)) { AndroidUtilities.runOnUIThread(() -> ProxyHosts.getInstance().check(0, settings, false, questions, timeoutMs, (time, beganAt) -> d.run(time))); return 0; }
        return checkProxyAt(settings, settings.getAddress(), questions, timeoutMs, d); }
    /** So many questions a connection through this proxy carries, and then it falls silent (the filter in Iran); not listed: any number. */
    public static final java.util.Map<String, Integer> carries = new java.util.HashMap<>();
    /** On a slow link a long check has no time for more questions than this. */
    public static int inTime = Integer.MAX_VALUE;
    /** After so many answers one through this proxy is so late that the check asks no more: it ends well, and with that number. Once. */
    public static final java.util.Map<String, Integer> cutShort = new java.util.HashMap<>();
    /** How long (ms) this proxy leaves a connection open before it closes it by itself: a new value each time. Only looked at where {@link #carries} has something. */
    public static final java.util.Map<String, java.util.function.LongSupplier> closes = new java.util.HashMap<>();
    /** The long checks of auto-switch and Check Now, by name, and those that a screen makes by itself. */
    public static final List<String> longChecks = new ArrayList<>(), proofs = new ArrayList<>();
    /**
     * What the native client says of a check with this result, and when. A scenario's delay is that of the whole check; only where some connections
     * do not last (carries) do the further questions take their time: 30 ms each and a round trip, or the silence that ends them.
     */
    private static void answer(ProxySettings settings, int questions, int timeoutMs, long delay, long result, RequestTimeDelegate d) {
        if (timeoutMs > 0 && (delay < 0 || delay > timeoutMs)) { AndroidUtilities.runOnUIThread(() -> d.run(-1), timeoutMs); return; }
        if (delay < 0) return;
        if (result < 0) { AndroidUtilities.runOnUIThread(() -> d.run(result), delay); return; }
        final boolean web = settings.getType() == org.telegram.utils.proxy.ProxySettings.Type.WEB;
        if (web) { AndroidUtilities.runOnUIThread(() -> d.run(CheckAnswer.passed(0, result, 0)), delay); return; } // one question, and nobody counts
        final int asked = Math.min(questions, inTime); // what a slow link has time for, in 8 s
        if (carries.isEmpty()) { AndroidUtilities.runOnUIThread(() -> d.run(CheckAnswer.passed(asked, result, asked < questions ? 8_000 : 0)), delay + (asked < questions ? 8_000 : 0)); return; }
        final int most = carries.getOrDefault(settings.getAddress(), questions), late = Math.min(inTime, cutShort.getOrDefault(settings.getAddress(), questions));
        if (late < Math.min(questions, most)) { cutShort.remove(settings.getAddress()); AndroidUtilities.runOnUIThread(() -> d.run(CheckAnswer.passed(late, result, 30L * late + 2 * result + 1_000)), delay + 30L * late + 2 * result + 1_000); return; }
        final long asks = 30L * (questions - 1) + result, life = closes.containsKey(settings.getAddress()) ? closes.get(settings.getAddress()).getAsLong() : Long.MAX_VALUE;
        if (most >= questions && life < asks) { // the proxy closes it by itself
            final int before = (int) Math.min(questions, Math.max(CheckAnswer.QUESTIONS, life / 30)); // it works: ProxyCheckInfo.closed(), R255
            AndroidUtilities.runOnUIThread(() -> d.run(CheckAnswer.brokeOff(before, result, life)), delay + life);
            return; }
        final long further = most < questions ? 30L * most + Math.max(2000, 4 * result) : asks;
        AndroidUtilities.runOnUIThread(() -> d.run(most < questions ? CheckAnswer.brokeOff(most, result, further) : CheckAnswer.passed(questions, result, further)), delay + further); }
    /** Scripts of what one address of a name does; null: all are the proxy. */
    public interface At { long delay(ProxySettings s, String ip); long result(ProxySettings s, String ip); }
    public static At at;
    public static final List<String> asked = new ArrayList<>();
    /** Addresses that let nothing through. */
    public static final java.util.Set<String> blocked = new java.util.HashSet<>();
    public long checkProxyAt(ProxySettings settings, String ip, int questions, int timeoutMs, RequestTimeDelegate d) {
        asked.add(ip);
        if (questions > CheckAnswer.QUESTIONS) longChecks.add(settings.getAddress());
        if (blocked.contains(ip)) {
            org.telegram.messenger.FileLog.d("    native check " + settings.getAddress() + " at " + ip + ", which is blocked");
            AndroidUtilities.runOnUIThread(() -> d.run(-1), timeoutMs > 0 ? timeoutMs : 10_000);
            return 0; }
        if (at != null) {
            org.telegram.messenger.FileLog.d("    native check " + settings.getAddress() + " at " + ip);
            final long delay = at.delay(settings, ip), result = at.result(settings, ip);
            answer(settings, questions, timeoutMs, delay, result, d);
            return 0; }
        checks.add(settings.getAddress());
        org.telegram.messenger.FileLog.d("    native check " + settings.getAddress());
        if (link != null) { link.check(settings, result -> answer(settings, questions, 0, 0, result, d)); return 0; }
        final long delay = network.delay(settings), result = network.result(settings);
        answer(settings, questions, timeoutMs, delay, result, d);
        return 0; }
}
