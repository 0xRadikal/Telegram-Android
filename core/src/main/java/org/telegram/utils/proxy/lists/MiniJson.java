package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small, strict JSON reader (RFC 8259) with a nesting limit.
 * Why not org.json: on Android its JSONTokener.nextValue → readObject/readArray → nextValue recursion has no depth
 * limit (AOSP libcore, checked 2026-12-06), so a 512 KiB body of '[' would overflow the stack; and in JVM unit
 * tests org.json is only a stub. Objects keep insertion order; for a duplicate key the FIRST value wins.
 * Values: Map, List, String, Long (integers that fit), Double, Boolean, and {@link #NULL}.
 */
public final class MiniJson {
    public static final Object NULL = new Object() {
        @Override public String toString() { return "null"; }
    };

    public static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        public ParseException(String message, int position) {
            super(message + " at " + position);
        }
    }

    private final String s;
    private int pos;

    private MiniJson(String s) {
        this.s = s;
    }

    public static Object parse(String text) throws ParseException {
        MiniJson p = new MiniJson(text);
        p.skipWs();
        Object v = p.value(0);
        p.skipWs();
        if (p.pos != p.s.length()) {
            throw new ParseException("trailing data", p.pos);
        }
        return v;
    }

    private Object value(int depth) throws ParseException {
        if (depth > Limits.MAX_JSON_DEPTH) {
            throw new ParseException("nesting too deep", pos);
        }
        if (pos >= s.length()) throw new ParseException("unexpected end", pos);
        char c = s.charAt(pos);
        switch (c) {
            case '{': return object(depth);
            case '[': return array(depth);
            case '"': return string();
            case 't': return literal("true", Boolean.TRUE);
            case 'f': return literal("false", Boolean.FALSE);
            case 'n': return literal("null", NULL);
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                throw new ParseException("unexpected character", pos);
        }
    }

    private Map<String, Object> object(int depth) throws ParseException {
        Map<String, Object> m = new LinkedHashMap<>();
        pos++; // {
        skipWs();
        if (peek() == '}') { pos++; return m; }
        while (true) {
            skipWs();
            if (peek() != '"') throw new ParseException("expected key", pos);
            String key = string();
            skipWs();
            if (peek() != ':') throw new ParseException("expected ':'", pos);
            pos++;
            skipWs();
            Object v = value(depth + 1);
            if (!m.containsKey(key)) m.put(key, v);
            skipWs();
            char c = peek();
            if (c == ',') { pos++; continue; }
            if (c == '}') { pos++; return m; }
            throw new ParseException("expected ',' or '}'", pos);
        }
    }

    private List<Object> array(int depth) throws ParseException {
        List<Object> list = new ArrayList<>();
        pos++; // [
        skipWs();
        if (peek() == ']') { pos++; return list; }
        while (true) {
            skipWs();
            list.add(value(depth + 1));
            skipWs();
            char c = peek();
            if (c == ',') { pos++; continue; }
            if (c == ']') { pos++; return list; }
            throw new ParseException("expected ',' or ']'", pos);
        }
    }

    private String string() throws ParseException {
        pos++; // opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= s.length()) throw new ParseException("unterminated string", pos);
            char c = s.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c < 0x20) throw new ParseException("control character in string", pos - 1);
            if (c != '\\') { sb.append(c); continue; }
            if (pos >= s.length()) throw new ParseException("bad escape", pos);
            char e = s.charAt(pos++);
            switch (e) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    if (pos + 4 > s.length()) throw new ParseException("bad unicode escape", pos);
                    int v = 0;
                    for (int i = 0; i < 4; i++) {
                        int d = Character.digit(s.charAt(pos + i), 16);
                        if (d < 0) throw new ParseException("bad unicode escape", pos);
                        v = v * 16 + d;
                    }
                    pos += 4;
                    sb.append((char) v); // surrogate pairs arrive as two escapes and combine naturally
                    break;
                default:
                    throw new ParseException("bad escape", pos - 1);
            }
        }
    }

    private Object number() throws ParseException {
        int start = pos;
        if (peek() == '-') pos++;
        if (peek() == '0') {
            pos++;
        } else if (peek() >= '1' && peek() <= '9') {
            while (peek() >= '0' && peek() <= '9') pos++;
        } else {
            throw new ParseException("bad number", pos);
        }
        boolean integral = true;
        if (peek() == '.') {
            integral = false;
            pos++;
            if (!(peek() >= '0' && peek() <= '9')) throw new ParseException("bad fraction", pos);
            while (peek() >= '0' && peek() <= '9') pos++;
        }
        if (peek() == 'e' || peek() == 'E') {
            integral = false;
            pos++;
            if (peek() == '+' || peek() == '-') pos++;
            if (!(peek() >= '0' && peek() <= '9')) throw new ParseException("bad exponent", pos);
            while (peek() >= '0' && peek() <= '9') pos++;
        }
        String text = s.substring(start, pos);
        if (integral && text.length() <= 18) {
            return Long.parseLong(text);
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            throw new ParseException("bad number", start);
        }
    }

    private Object literal(String word, Object v) throws ParseException {
        if (!s.startsWith(word, pos)) throw new ParseException("bad literal", pos);
        pos += word.length();
        return v;
    }

    private char peek() {
        return pos < s.length() ? s.charAt(pos) : '\0';
    }

    private void skipWs() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++; else break;
        }
    }
}
