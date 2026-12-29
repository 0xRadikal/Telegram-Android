package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The addresses of proxies that have a name (SPEC §5.6), and which to try first.
 * <p>
 * Of 3,207 public proxies with a name, 1,432 have several addresses, because networks block addresses one by one: measured from
 * home and mobile networks in Iran, names had one address of four, or two of three, that answered. tgnet's engine tries one at a
 * time, 12 s each. And where a network's DNS lies about a name, a right answer from elsewhere is worth keeping.
 * <p>
 * An address need not be trusted: a proxy proves itself with its secret, and Telegram's server behind it with its key. A wrong
 * address only costs a try. So everything that anybody answered is kept, the likely ones first.
 * Times are wall-clock ms, as the book is saved. A network is a small number the caller gives (Wi-Fi, mobile data).
 */
public final class HostBook {
    public static final int MAX_HOSTS = 1_000;
    public static final int MAX_ADDRESSES = 10;
    /** An answer is used without asking again for so long, as in tgnet's own cache of names. */
    public static final long FRESH_MS = 5 * 60_000L;
    /** An address that did not answer is tried last for so long. */
    static final long FAILED_MS = 30 * 60_000L;
    /** One that worked is kept for so long after DNS has stopped naming it: DNS may be the one that is wrong. */
    static final long KEPT_MS = 7 * 24 * 60 * 60_000L;

    private static final class Address {
        final String ip;
        boolean secure;             // named by secure DNS
        long namedAt, secureAt;     // the last time, by anybody and by secure DNS
        final Map<Integer, Long> worked = new LinkedHashMap<>(); // network -> when
        final Map<Integer, Long> failed = new LinkedHashMap<>();
        final Map<Integer, Long> vain = new LinkedHashMap<>();   // network -> how often it was asked when nobody answered

        Address(String ip) {
            this.ip = ip;
        }

        long lastWorked() {
            long last = 0;
            for (long t : worked.values()) last = Math.max(last, t);
            return last;
        }
    }

    private static final class Host {
        final List<Address> addresses = new ArrayList<>();
        long askedAt;               // the last answer, from anybody
        long secureAt;              // the last one from secure DNS
    }

    /** The least recently used first. */
    private final LinkedHashMap<String, Host> hosts = new LinkedHashMap<>(16, 0.75f, true);

    /** True for a name; false for an address, which needs no DNS. */
    public static boolean isName(String host) {
        if (host == null || host.isEmpty() || host.indexOf(':') >= 0) return false;
        return IpLiteralPolicy.parseStrictIpv4(host) < 0;
    }

    /** As DNS compares names: no case, no dot at the end. */
    static String key(String host) {
        final String h = host.trim().toLowerCase(Locale.ROOT);
        return h.endsWith(".") && h.length() > 1 ? h.substring(0, h.length() - 1) : h;
    }

    /**
     * What filters answer instead of an address (REVIEW R262): in Iran the state's own servers, 10.10.34.34 to 36, which are silent; and "none",
     * 0.0.0.0. Nobody is asked there. (Before, such an address was asked first for as long as nobody had named another one: 5 to 12 s each time.)
     */
    static boolean isLie(String ip) {
        final long v4 = ip == null ? -1 : IpLiteralPolicy.parseStrictIpv4(ip);
        return v4 >= 0x0A0A2222L && v4 <= 0x0A0A2224L || v4 >= 0 && v4 < 0x01000000L || "::".equals(ip) || ip != null && ip.startsWith("2001:4188:2:600:10:10:34:3");
    }

    /** Whether there is an address among them that a proxy may have. If the network's DNS says none, only secure DNS can help. */
    public static boolean isUseful(Collection<String> ips) {
        if (ips != null) for (String ip : ips) if (isAddress(ip)) return true;
        return false;
    }

    private static boolean isAddress(String ip) {
        return ip != null && !isLie(ip) && (IpLiteralPolicy.parseStrictIpv4(ip) >= 0 || ip.indexOf(':') >= 0 && IpLiteralPolicy.parseIpv6(ip) != null);
    }

    /**
     * What DNS says about a name. An address of a local network is not one of a public proxy: a filter may answer with one. It is kept only if
     * nobody has ever named another one, since a proxy may stand in the user's own network. What is known to be a lie is never kept.
     * @param secure from secure DNS (DNS over HTTPS), which no network on the way can change
     * @return true if there is an address now that was not known
     */
    public boolean named(String host, Collection<String> ips, boolean secure, long now) {
        final String key = key(host);
        Host h = hosts.get(key);
        boolean anyPublic = false;
        for (String ip : ips) anyPublic |= isAddress(ip) && !IpLiteralPolicy.isForbidden(ip);
        if (h != null) for (Address a : h.addresses) anyPublic |= !IpLiteralPolicy.isForbidden(a.ip);
        final List<String> good = new ArrayList<>();
        for (String ip : ips) {
            if (isAddress(ip) && !good.contains(ip) && !(anyPublic && IpLiteralPolicy.isForbidden(ip))) good.add(ip);
        }
        if (good.isEmpty()) return false; // nothing said, or only a lie: what is known stays, and is asked for again
        if (h == null) hosts.put(key, h = new Host());
        h.askedAt = Math.max(h.askedAt, now);
        if (secure) h.secureAt = Math.max(h.secureAt, now);
        boolean isNew = false;
        for (String ip : good) {
            Address a = find(h, ip);
            if (a == null) {
                h.addresses.add(a = new Address(ip));
                isNew = true;
            }
            a.secure |= secure;
            a.namedAt = now;
            if (secure) a.secureAt = now;
        }
        for (Iterator<Address> it = h.addresses.iterator(); it.hasNext(); ) {
            final Address a = it.next();
            final boolean gone = a.namedAt < now - FRESH_MS && !good.contains(a.ip); // no answer of these minutes names it
            if (anyPublic && IpLiteralPolicy.isForbidden(a.ip) || gone && now - a.lastWorked() > KEPT_MS) it.remove();
        }
        while (h.addresses.size() > MAX_ADDRESSES) h.addresses.remove(leastLikely(h));
        for (Iterator<String> it = hosts.keySet().iterator(); hosts.size() > MAX_HOSTS && it.hasNext(); ) {
            it.next();
            it.remove();
        }
        return isNew;
    }

    private static Address find(Host h, String ip) {
        for (Address a : h.addresses) if (a.ip.equals(ip)) return a;
        return null;
    }

    private static Address leastLikely(Host h) {
        Address worst = null;
        for (Address a : h.addresses) {
            if (worst == null || a.lastWorked() < worst.lastWorked() || a.lastWorked() == worst.lastWorked() && a.namedAt < worst.namedAt) worst = a;
        }
        return worst;
    }

    /**
     * The addresses in the order to try them on this network; empty: none is known. After the one that has worked, those that have been
     * asked in vain least often come first. One name in three has five addresses or more; on a slow link a check is over after the
     * fourth, and a proxy whose first four were blocked was "Unavailable" at every check.
     */
    public List<String> order(String host, final int network, final long now) {
        final Host h = hosts.get(key(host));
        if (h == null) return new ArrayList<>();
        final List<Address> sorted = new ArrayList<>(h.addresses);
        final Comparator<Address> likely = new Comparator<Address>() { // stable: DNS's own order otherwise
            @Override
            public int compare(Address a, Address b) {
                final int ra = rank(a, network, now), rb = rank(b, network, now);
                if (ra != rb) return ra < rb ? -1 : 1;
                if (ra == 0) return Long.compare(at(b.worked, network), at(a.worked, network));     // the latest success here first
                if (ra == 3) return Long.compare(at(a.failed, network), at(b.failed, network));     // the oldest failure first
                return 0;
            }
        };
        Collections.sort(sorted, likely);
        final Address first = !sorted.isEmpty() && rank(sorted.get(0), network, now) == 0 ? sorted.get(0) : null;
        Collections.sort(sorted, new Comparator<Address>() {
            @Override
            public int compare(Address a, Address b) {
                if (a == first || b == first) return a == b ? 0 : a == first ? -1 : 1;
                final boolean fa = rank(a, network, now) == 3, fb = rank(b, network, now) == 3;
                return fa || fb ? Boolean.compare(fa, fb) : Long.compare(at(a.vain, network), at(b.vain, network));
            }
        });
        final List<String> out = new ArrayList<>(sorted.size());
        for (Address a : sorted) out.add(a.ip);
        return out;
    }

    /** 0 has worked, on this network or another, 1 named by secure DNS, 2 by the network's, 3 did not answer here lately. */
    private static int rank(Address a, int network, long now) {
        final long worked = at(a.worked, network), failed = at(a.failed, network);
        if (failed > worked && now - failed < FAILED_MS) return 3;
        if (a.lastWorked() > 0) return 0;
        return a.secure ? 1 : 2;
    }

    private static long at(Map<Integer, Long> m, int network) {
        final Long t = m.get(network);
        return t == null ? 0 : t;
    }

    /** Whether an answer is young enough not to ask again; without one from secure DNS, if that is wanted, it is not. */
    public boolean isFresh(String host, boolean wantsSecure, long now) {
        final Host h = hosts.get(key(host));
        if (h == null) return false;
        final long at = wantsSecure ? h.secureAt : h.askedAt;
        return at > 0 && now >= at && now - at < FRESH_MS;
    }

    /** A proxy answered at this address. */
    public void worked(String host, String ip, int network, long now) {
        final Host h = hosts.get(key(host));
        final Address a = h == null ? null : find(h, ip);
        if (a == null) return;
        a.worked.put(network, now);
        for (Address other : h.addresses) other.vain.remove(network);
    }

    /** No address of the host answered; this one was asked. That may be the network's fault: it only changes whose turn it is. */
    public void inVain(String host, String ip, int network) {
        final Host h = hosts.get(key(host));
        final Address a = h == null ? null : find(h, ip);
        if (a != null) a.vain.put(network, at(a.vain, network) + 1);
    }

    /** No proxy answered at this address, while another one did, or while the network was known to work. */
    public void failed(String host, String ip, int network, long now) {
        final Host h = hosts.get(key(host));
        final Address a = h == null ? null : find(h, ip);
        if (a != null) a.failed.put(network, now);
    }

    public int size() {
        return hosts.size();
    }

    // ---- saved: the addresses that have worked, and those that secure DNS has named, for a day when no DNS answers

    /** In the place of a network: named by secure DNS, then. */
    private static final int NAMED = -1;

    /** One line per host: name, then "ip network when" for every success, and for the last time that secure DNS named it. */
    public String save() {
        final StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Host> e : hosts.entrySet()) {
            final int from = b.length();
            for (Address a : e.getValue().addresses) {
                for (Map.Entry<Integer, Long> w : a.worked.entrySet()) {
                    b.append(b.length() == from ? e.getKey() : "").append(' ').append(a.ip).append(' ').append(w.getKey()).append(' ').append(w.getValue());
                }
                if (a.secure && a.secureAt > 0) b.append(b.length() == from ? e.getKey() : "").append(' ').append(a.ip).append(' ').append(NAMED).append(' ').append(a.secureAt);
            }
            if (b.length() > from) b.append('\n');
        }
        return b.toString();
    }

    /** What {@link #save} wrote; a line that does not read is left out. */
    public static HostBook load(String saved, long now) {
        final HostBook book = new HostBook();
        if (saved == null) return book;
        for (String line : saved.split("\n")) {
            final String[] f = line.split(" ");
            if (f.length < 4 || f.length % 3 != 1 || !isName(f[0]) || book.hosts.size() >= MAX_HOSTS) continue;
            final Host h = new Host();
            try {
                for (int i = 1; i < f.length; i += 3) {
                    final long at = Long.parseLong(f[i + 2]);
                    if (!isAddress(f[i]) || at <= 0 || at > now + FRESH_MS || now - at > KEPT_MS) continue; // from the future: the clock was wrong
                    Address a = find(h, f[i]);
                    if (a == null) {
                        if (h.addresses.size() >= MAX_ADDRESSES) continue;
                        h.addresses.add(a = new Address(f[i]));
                    }
                    final int network = Integer.parseInt(f[i + 1]);
                    if (network == NAMED) {
                        a.secure = true;
                        a.namedAt = a.secureAt = at;
                    } else {
                        a.worked.put(network, at);
                    }
                }
            } catch (NumberFormatException e) {
                continue;
            }
            if (!h.addresses.isEmpty()) book.hosts.put(key(f[0]), h);
        }
        return book;
    }
}
