package org.telegram.tgnet;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.ProxySettings;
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
    public int sendRequest(TLObject req, RequestDelegate d, int flags) {
        requests.add(req.getClass().getSimpleName());
        org.telegram.messenger.FileLog.d("    request " + req.getClass().getSimpleName());
        if (api != null) api.answer(req, d);
        return requests.size(); }
    /** A whole session with Telegram's server, instead of single answers (chats/SimChats). */
    public interface Session { int send(TLObject req, RequestDelegate d); void cancel(int token); }
    public static Session session;
    public int sendRequest(TLObject req, RequestDelegate d) { return session.send(req, d); }
    public void cancelRequest(int token, boolean notifyServer) { session.cancel(token); }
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
    public long checkProxy(ProxySettings settings, RequestTimeDelegate d) {
        if (ProxyHosts.hasName(settings)) { AndroidUtilities.runOnUIThread(() -> ProxyHosts.getInstance().check(0, settings, false, (time, beganAt) -> d.run(time))); return 0; }
        return checkProxyAt(settings, settings.getAddress(), d); }
    /** Scripts of what one address of a name does; null: all are the proxy. */
    public interface At { long delay(ProxySettings s, String ip); long result(ProxySettings s, String ip); }
    public static At at;
    public static final List<String> asked = new ArrayList<>();
    /** Addresses that let nothing through. */
    public static final java.util.Set<String> blocked = new java.util.HashSet<>();
    public long checkProxyAt(ProxySettings settings, String ip, RequestTimeDelegate d) {
        asked.add(ip);
        if (blocked.contains(ip)) {
            org.telegram.messenger.FileLog.d("    native check " + settings.getAddress() + " at " + ip + ", which is blocked");
            AndroidUtilities.runOnUIThread(() -> d.run(-1), 10_000);
            return 0; }
        if (at != null) {
            org.telegram.messenger.FileLog.d("    native check " + settings.getAddress() + " at " + ip);
            final long delay = at.delay(settings, ip), result = at.result(settings, ip);
            if (delay >= 0) AndroidUtilities.runOnUIThread(() -> d.run(result), delay);
            return 0; }
        checks.add(settings.getAddress());
        org.telegram.messenger.FileLog.d("    native check " + settings.getAddress());
        if (link != null) { link.check(settings, d); return 0; }
        final long delay = network.delay(settings), result = network.result(settings);
        if (delay >= 0) AndroidUtilities.runOnUIThread(() -> d.run(result), delay);
        return 0; }
}
