package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Query-string handling with the semantics of {@code android.net.Uri.getQueryParameter} on the reference client
 * (AOSP Uri.java, checked 2026-12-06): the query ends at the first '#', parameters split on '&', name and value
 * split on the first '=', the FIRST occurrence of a name wins, '+' decodes to a space, %XX is UTF-8.
 * Invalid escapes are kept literally; invalid UTF-8 becomes U+FFFD.
 */
public final class QueryParams {
    private QueryParams() {}

    /** @param rawQuery the part after '?' (a '#' and everything after it is ignored here as well). */
    public static Map<String, String> parse(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        int hash = rawQuery.indexOf('#');
        String q = hash >= 0 ? rawQuery.substring(0, hash) : rawQuery;
        int start = 0;
        while (start <= q.length()) {
            int amp = q.indexOf('&', start);
            int end = amp >= 0 ? amp : q.length();
            if (end > start) {
                String part = q.substring(start, end);
                int eq = part.indexOf('=');
                String name = decode(eq >= 0 ? part.substring(0, eq) : part);
                String value = eq >= 0 ? decode(part.substring(eq + 1)) : "";
                if (!name.isEmpty() && !result.containsKey(name)) {
                    result.put(name, value);
                }
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return result;
    }

    public static String decode(String s) {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length() && hexValue(s.charAt(i + 1)) >= 0 && hexValue(s.charAt(i + 2)) >= 0) {
                pending.write(hexValue(s.charAt(i + 1)) * 16 + hexValue(s.charAt(i + 2)));
                i += 3;
                continue;
            }
            flush(pending, out);
            out.append(c == '+' ? ' ' : c);
            i++;
        }
        flush(pending, out);
        return out.toString();
    }

    /** Percent-encodes everything except RFC 3986 unreserved characters, as SPEC §2 sender rule 1 requires. */
    public static String encode(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int v = b & 0xff;
            if ((v >= 'A' && v <= 'Z') || (v >= 'a' && v <= 'z') || (v >= '0' && v <= '9')
                    || v == '-' || v == '.' || v == '_' || v == '~') {
                out.append((char) v);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(v >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(v & 0xf, 16)));
            }
        }
        return out.toString();
    }

    private static void flush(ByteArrayOutputStream pending, StringBuilder out) {
        if (pending.size() == 0) {
            return;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            out.append(decoder.decode(ByteBuffer.wrap(pending.toByteArray())));
        } catch (CharacterCodingException impossibleWithReplace) {
            out.append('�');
        }
        pending.reset();
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }
}
