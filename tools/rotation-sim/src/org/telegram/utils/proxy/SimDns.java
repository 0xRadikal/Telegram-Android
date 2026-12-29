package org.telegram.utils.proxy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
/** DNS as a scenario wants it. Unless told otherwise, a name has one address, and both the phone's DNS and secure DNS say so at once. */
public final class SimDns implements ProxyHosts.Dns {
    /** What each says of a name, and after how long; null: it does not answer. */
    public final Map<String, List<String>> phone = new HashMap<>(), secure = new HashMap<>();
    public long phoneMs = 0, secureMs = 0;
    public boolean phoneSilent, secureSilent;
    public int phoneAsked, secureAsked, forgotten;
    public final List<String[]> servers = new ArrayList<>();
    /** Whether there is a network that carries a question. */
    public java.util.function.BooleanSupplier online = () -> true;
    public static SimDns install() { final SimDns d = new SimDns(); ProxyHosts.dns = d; return d; }
    public static ProxyHosts.Dns current() { return ProxyHosts.dns; }
    public static String addressOf(String host) { int h = host.hashCode() & 0xffff; return "198.51." + (h >> 8) + "." + (h & 255); }
    public void name(String host, String... ips) { phone.put(host, Arrays.asList(ips)); secure.put(host, Arrays.asList(ips)); }
    @Override public void phone(String host, Utilities.Callback<List<String>> done) {
        phoneAsked++;
        if (!online.getAsBoolean()) { AndroidUtilities.runOnUIThread(() -> done.run(new ArrayList<>()), 5_000); return; }
        final List<String> a = phoneSilent ? null : phone.containsKey(host) ? phone.get(host) : Arrays.asList(addressOf(host));
        AndroidUtilities.runOnUIThread(() -> done.run(a), phoneMs); }
    @Override public void one(String host, String server, Utilities.Callback<List<String>> done) { secure(host, new String[] {server}, false, done); }
    @Override public void secure(String host, String[] asked, boolean slowLink, Utilities.Callback<List<String>> done) {
        secureAsked++; servers.add(asked);
        if (!online.getAsBoolean()) { AndroidUtilities.runOnUIThread(() -> done.run(null), 9_000); return; }
        final List<String> a = secureSilent ? null : secure.containsKey(host) ? secure.get(host) : Arrays.asList(addressOf(host));
        AndroidUtilities.runOnUIThread(() -> done.run(a), secureMs); }
    @Override public void forget() { forgotten++; }
}
