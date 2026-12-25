package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.List;

/**
 * The question and the answer of DNS over HTTPS (RFC 8484, with the messages of RFC 1035), for the IPv4 addresses of a name. Every
 * provider speaks it; the JSON that some offer as well is each one's own.
 */
public final class DnsMessage {
    private DnsMessage() {}

    private static final int A = 1, IN = 1;
    private static final int MAX_NAME = 253, MAX_LABEL = 63;

    /** The question, or null if this is no name that DNS can hold. */
    public static byte[] question(String host) {
        final String name = HostBook.key(host);
        if (name.isEmpty() || name.length() > MAX_NAME) return null;
        final byte[] q = new byte[12 + name.length() + 2 + 4];
        q[2] = 1;                                   // recursion desired; the id stays 0, so that the answer can be cached (RFC 8484, 4.1)
        q[5] = 1;                                   // one question
        int p = 12;
        for (String label : name.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > MAX_LABEL) return null;
            q[p++] = (byte) label.length();
            for (int i = 0; i < label.length(); i++) {
                final char c = label.charAt(i);
                if (c <= ' ' || c >= 127) return null; // the app keeps names in ASCII (IDN)
                q[p++] = (byte) c;
            }
        }
        p++;                                        // the root
        q[p + 1] = A;
        q[p + 3] = IN;
        return q;
    }

    /** The question as the value of the parameter "dns": Base64url without padding. */
    public static String parameter(byte[] question) {
        final String digits = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        final StringBuilder b = new StringBuilder((question.length * 4 + 2) / 3);
        for (int i = 0; i < question.length; i += 3) {
            final int n = question.length - i;
            final int v = (question[i] & 0xff) << 16 | (n > 1 ? question[i + 1] & 0xff : 0) << 8 | (n > 2 ? question[i + 2] & 0xff : 0);
            b.append(digits.charAt(v >> 18)).append(digits.charAt(v >> 12 & 63));
            if (n > 1) b.append(digits.charAt(v >> 6 & 63));
            if (n > 2) b.append(digits.charAt(v & 63));
        }
        return b.toString();
    }

    /** The addresses in an answer; empty: the name has none; null: that is no answer, or one that tells of a server's trouble. */
    public static List<String> addresses(byte[] m) {
        if (m == null || m.length < 12 || (m[2] & 0x80) == 0) return null;
        final int code = m[3] & 0x0f;
        if (code != 0 && code != 3) return null;    // 3: there is no such name
        final List<String> out = new ArrayList<>();
        int p = 12;
        for (int i = u16(m, 4); i > 0; i--) {
            p = skipName(m, p);
            if (p < 0 || p + 4 > m.length) return null;
            p += 4;
        }
        for (int i = u16(m, 6); i > 0; i--) {
            p = skipName(m, p);
            if (p < 0 || p + 10 > m.length) return null;
            final int type = u16(m, p), cls = u16(m, p + 2), size = u16(m, p + 8);
            p += 10;
            if (p + size > m.length) return null;
            if (type == A && cls == IN && size == 4) {
                final String ip = (m[p] & 0xff) + "." + (m[p + 1] & 0xff) + "." + (m[p + 2] & 0xff) + "." + (m[p + 3] & 0xff);
                if (!out.contains(ip)) out.add(ip);
            }
            p += size;
        }
        return out;
    }

    private static int u16(byte[] m, int p) {
        return (m[p] & 0xff) << 8 | m[p + 1] & 0xff;
    }

    /** @return the position after a name, which ends with an empty label or with a pointer; -1: it does not end */
    private static int skipName(byte[] m, int at) {
        int p = at;
        while (p < m.length) {
            final int n = m[p] & 0xff;
            if (n == 0) return p + 1;
            if ((n & 0xc0) == 0xc0) return p + 2 <= m.length ? p + 2 : -1;
            if ((n & 0xc0) != 0) return -1;
            p += n + 1;
        }
        return -1;
    }
}
