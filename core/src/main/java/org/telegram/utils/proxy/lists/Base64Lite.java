package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;

/**
 * Small Base64 codec for this package. java.util.Base64 needs API 26 and the app's minSdk is 23, and
 * android.util.Base64 is not available in JVM unit tests, so the package carries its own.
 * Decoding accepts the standard and URL-safe alphabets, ignores whitespace, and treats padding as optional.
 */
public final class Base64Lite {
    private Base64Lite() {}

    private static final char[] URL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    /** True if the text consists only of Base64/Base64url characters, whitespace and trailing padding. */
    public static boolean looksLikeBase64(String s) {
        int significant = 0;
        boolean paddingSeen = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isWhitespace(c)) continue;
            if (c == '=') { paddingSeen = true; continue; }
            if (paddingSeen || value(c) < 0) return false;
            significant++;
        }
        return significant >= 4 && significant % 4 != 1;
    }

    /** @return decoded bytes, or null if the input is not valid Base64. */
    public static byte[] decode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length() * 3 / 4);
        int buffer = 0, bits = 0, count = 0;
        boolean paddingSeen = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isWhitespace(c)) continue;
            if (c == '=') { paddingSeen = true; continue; }
            if (paddingSeen) return null;
            int v = value(c);
            if (v < 0) return null;
            buffer = (buffer << 6) | v;
            bits += 6;
            count++;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xff);
            }
        }
        if (count % 4 == 1) return null;
        return out.toByteArray();
    }

    public static String encodeUrlNoPadding(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length * 4 + 2) / 3);
        int i = 0;
        for (; i + 2 < data.length; i += 3) {
            int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
            sb.append(URL_SAFE[(n >> 18) & 63]).append(URL_SAFE[(n >> 12) & 63])
              .append(URL_SAFE[(n >> 6) & 63]).append(URL_SAFE[n & 63]);
        }
        int rest = data.length - i;
        if (rest == 1) {
            int n = (data[i] & 0xff) << 16;
            sb.append(URL_SAFE[(n >> 18) & 63]).append(URL_SAFE[(n >> 12) & 63]);
        } else if (rest == 2) {
            int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
            sb.append(URL_SAFE[(n >> 18) & 63]).append(URL_SAFE[(n >> 12) & 63]).append(URL_SAFE[(n >> 6) & 63]);
        }
        return sb.toString();
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\n' || c == '\r' || c == '\t';
    }

    private static int value(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+' || c == '-') return 62;
        if (c == '/' || c == '_') return 63;
        return -1;
    }
}
