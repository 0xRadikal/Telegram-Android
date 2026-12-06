package org.telegram.utils.proxy.lists;

/**
 * SPEC §5.2 IP-literal policy: a remote list must not make the client connect to the user's local network.
 * A host is an IP literal if it parses as IPv4/IPv6, or if its last label "ends in a number" (WHATWG URL rule,
 * as Telegram Desktop's LastLabelIsNumeric): then shorthand forms like 127.1 or 0x7f.1 count as IP literals too.
 * IP literals that are not strict dotted-quad IPv4 or valid IPv6, or that fall in a local/special range, are rejected.
 * Hostnames are allowed (a name resolving to a private address cannot be detected at import time — documented limit).
 */
public final class IpLiteralPolicy {
    private IpLiteralPolicy() {}

    /** @return true if the entry must be rejected. */
    public static boolean isForbidden(String rawHost) {
        if (rawHost == null) return true;
        String host = rawHost.trim();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.isEmpty()) return true;
        if (host.indexOf('%') >= 0) return true;            // IPv6 zone id: only meaningful on the local link
        if (host.indexOf(':') >= 0) {
            int[] v6 = parseIpv6(host);
            return v6 == null || isForbiddenV6(v6);
        }
        long v4 = parseStrictIpv4(host);
        if (v4 >= 0) return isForbiddenV4(v4);
        return lastLabelIsNumeric(host);                     // shorthand/hex/octal IPv4 forms: never valid here
    }

    static boolean lastLabelIsNumeric(String host) {
        String h = host.endsWith(".") && host.length() > 1 ? host.substring(0, host.length() - 1) : host;
        String label = h.substring(h.lastIndexOf('.') + 1);
        if (label.isEmpty()) return false;
        boolean hex = label.length() > 1 && (label.startsWith("0x") || label.startsWith("0X"));
        String digits = hex ? label.substring(2) : label;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            boolean dec = c >= '0' && c <= '9';
            boolean hx = (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!dec && !(hex && hx)) return false;
        }
        return true;
    }

    /** Strict dotted quad, no leading zeros (except "0"). @return the address or -1. */
    static long parseStrictIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return -1;
        long v = 0;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return -1;
            if (p.length() > 1 && p.charAt(0) == '0') return -1;
            for (int i = 0; i < p.length(); i++) if (p.charAt(i) < '0' || p.charAt(i) > '9') return -1;
            int n = Integer.parseInt(p);
            if (n > 255) return -1;
            v = (v << 8) | n;
        }
        return v;
    }

    static boolean isForbiddenV4(long a) {
        return inV4(a, 0x00000000L, 8)      // 0.0.0.0/8
            || inV4(a, 0x0A000000L, 8)      // 10/8
            || inV4(a, 0x64400000L, 10)     // 100.64/10
            || inV4(a, 0x7F000000L, 8)      // 127/8
            || inV4(a, 0xA9FE0000L, 16)     // 169.254/16
            || inV4(a, 0xAC100000L, 12)     // 172.16/12
            || inV4(a, 0xC0A80000L, 16)     // 192.168/16
            || inV4(a, 0xE0000000L, 4)      // 224/4 multicast
            || inV4(a, 0xF0000000L, 4);     // 240/4 incl. 255.255.255.255
    }

    private static boolean inV4(long a, long net, int bits) {
        long mask = bits == 0 ? 0 : (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;
        return (a & mask) == (net & mask);
    }

    /** @param w eight 16-bit words. */
    static boolean isForbiddenV6(int[] w) {
        boolean firstFiveZero = w[0] == 0 && w[1] == 0 && w[2] == 0 && w[3] == 0 && w[4] == 0;
        if (firstFiveZero && w[5] == 0) {
            if (w[6] == 0 && (w[7] == 0 || w[7] == 1)) return true;  // :: and ::1
            return isForbiddenV4(embedded(w, 6));                    // ::a.b.c.d (deprecated compat form)
        }
        if (firstFiveZero && w[5] == 0xFFFF) return isForbiddenV4(embedded(w, 6));          // ::ffff:a.b.c.d
        if (w[0] == 0x0064 && w[1] == 0xFF9B && w[2] == 0 && w[3] == 0 && w[4] == 0 && w[5] == 0) {
            return isForbiddenV4(embedded(w, 6));                                           // 64:ff9b::/96 NAT64
        }
        if (w[0] == 0x0064 && w[1] == 0xFF9B && w[2] == 0x0001) return true;                // 64:ff9b:1::/48 local NAT64
        if (w[0] == 0x2002) return isForbiddenV4(embedded(w, 1));                            // 2002::/16 6to4
        if ((w[0] & 0xFE00) == 0xFC00) return true;                                         // fc00::/7
        if ((w[0] & 0xFFC0) == 0xFE80) return true;                                         // fe80::/10
        if ((w[0] & 0xFFC0) == 0xFEC0) return true;                                         // fec0::/10 site-local
        return (w[0] & 0xFF00) == 0xFF00;                                                   // ff00::/8 multicast
    }

    private static long embedded(int[] w, int i) {
        return ((long) w[i] << 16) | w[i + 1];
    }

    /** @return eight 16-bit words, or null. Accepts "::" compression and a trailing dotted-quad. */
    static int[] parseIpv6(String s) {
        String str = s;
        if (str.indexOf('.') >= 0) {
            int lastColon = str.lastIndexOf(':');
            if (lastColon < 0) return null;
            long v4 = parseStrictIpv4(str.substring(lastColon + 1));
            if (v4 < 0) return null;
            str = str.substring(0, lastColon + 1) + Long.toHexString(v4 >> 16) + ":" + Long.toHexString(v4 & 0xFFFF);
        }
        int dbl = str.indexOf("::");
        if (dbl >= 0 && str.indexOf("::", dbl + 1) >= 0) return null;
        String[] head, tail;
        if (dbl >= 0) {
            String h = str.substring(0, dbl), t = str.substring(dbl + 2);
            head = h.isEmpty() ? new String[0] : h.split(":", -1);
            tail = t.isEmpty() ? new String[0] : t.split(":", -1);
            if (head.length + tail.length > 7) return null;
        } else {
            head = str.split(":", -1);
            tail = new String[0];
            if (head.length != 8) return null;
        }
        int[] w = new int[8];
        int idx = 0;
        for (String g : head) { int v = group(g); if (v < 0) return null; w[idx++] = v; }
        idx = 8 - tail.length;
        for (String g : tail) { int v = group(g); if (v < 0) return null; w[idx++] = v; }
        return w;
    }

    private static int group(String g) {
        if (g.isEmpty() || g.length() > 4) return -1;
        int v = 0;
        for (int i = 0; i < g.length(); i++) {
            int d = Character.digit(g.charAt(i), 16);
            if (d < 0) return -1;
            v = v * 16 + d;
        }
        return v;
    }
}
