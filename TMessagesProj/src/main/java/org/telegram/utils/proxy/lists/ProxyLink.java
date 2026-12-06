package org.telegram.utils.proxy.lists;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A proxy link (SPEC §2): tg://proxy | tg://socks | tg://webproxy, the tg: short forms, and
 * https://t.me | telegram.me | telegram.dog /proxy | /socks | /webproxy.
 * Paths are matched EXACTLY (R29: the current client matches by prefix, so "proxylist" would look like "proxy").
 * On Android the adapter still builds the real ProxySettings with ProxySettings.fromUri; this class only
 * classifies the link, reads the new metadata (name, channel, list) and gives the identity used in tests.
 */
public final class ProxyLink {

    public enum Type { MTPROTO, SOCKS5, WEB }

    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,32}");

    public final Type type;
    public final String server;
    public final int port;          // 0 for WEB
    public final String user;       // "" unless SOCKS5
    public final String pass;       // "" unless SOCKS5
    public final String secret;     // "" for SOCKS5
    public final String name;       // sanitized, or null
    public final String channel;    // syntax-checked username, or null
    public final String list;       // https list URL, or null

    private ProxyLink(Type type, String server, int port, String user, String pass, String secret,
                      String name, String channel, String list) {
        this.type = type;
        this.server = server;
        this.port = port;
        this.user = user;
        this.pass = pass;
        this.secret = secret;
        this.name = name;
        this.channel = channel;
        this.list = list;
    }

    /** @return the parsed link, or null when the text is not a valid Telegram proxy link. */
    public static ProxyLink parse(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        Type type = typeOf(s);
        if (type == null) {
            return null;
        }
        int q = s.indexOf('?');
        if (q < 0) {
            return null;
        }
        return fromParams(type, QueryParams.parse(s.substring(q + 1)));
    }

    /** Builds a link from already-decoded fields (JSON entries use this). */
    public static ProxyLink fromParams(Type type, Map<String, String> p) {
        String server = first(p, "server", "host");
        if (server == null || server.trim().isEmpty()) {
            return null;
        }
        server = server.trim();
        int port = 0;
        String user = "", pass = "", secret = "";
        if (type == Type.WEB) {
            server = server.toLowerCase(Locale.ROOT);
            secret = value(p, "secret").toLowerCase(Locale.ROOT);
            if (secret.isEmpty()) {
                return null;
            }
        } else {
            port = parsePort(p.get("port"));
            if (port <= 0) {
                return null;
            }
            if (type == Type.SOCKS5) {
                user = value(p, "user");
                pass = value(p, "pass");
            } else {
                secret = value(p, "secret");
            }
        }
        String name = NameSanitizer.sanitize(p.get("name"), Limits.MAX_NAME_CODE_POINTS);
        String channel = validUsername(p.get("channel"));
        String list = validHttpsUrl(p.get("list"));
        return new ProxyLink(type, server, port, user, pass, secret, name, channel, list);
    }

    /** SPEC §5.3 identity and §7.3 fingerprint input: type|server|port|user|pass|secret. Metadata is not part of it. */
    public String identity() {
        return typeName(type) + "|" + server + "|" + port + "|" + user + "|" + pass + "|" + secret;
    }

    public static String typeName(Type t) {
        switch (t) {
            case SOCKS5: return "socks5";
            case WEB: return "web";
            default: return "mtproto";
        }
    }

    static Type typeOf(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        String command;
        if (lower.startsWith("tg://")) {
            command = lower.substring(5);
        } else if (lower.startsWith("tg:")) {
            command = lower.substring(3);
        } else if (lower.startsWith("https://") || lower.startsWith("http://")) {
            String rest = lower.substring(lower.indexOf("://") + 3);
            int slash = rest.indexOf('/');
            if (slash < 0) return null;
            String host = rest.substring(0, slash);
            if (!host.equals("t.me") && !host.equals("telegram.me") && !host.equals("telegram.dog")) {
                return null;
            }
            command = rest.substring(slash + 1);
        } else {
            return null;
        }
        int q = command.indexOf('?');
        if (q < 0) return null;
        String path = command.substring(0, q);
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        switch (path) {
            case "proxy": return Type.MTPROTO;
            case "socks": return Type.SOCKS5;
            case "webproxy": return Type.WEB;
            default: return null;
        }
    }

    static String validUsername(String v) {
        if (v == null) return null;
        String u = v.startsWith("@") ? v.substring(1) : v;
        return USERNAME.matcher(u).matches() ? u : null;
    }

    /** https only, at most 2048 chars, no userinfo, has a host. */
    static String validHttpsUrl(String v) {
        if (v == null || v.length() > Limits.MAX_URL_CHARS) return null;
        String t = v.trim();
        if (!t.regionMatches(true, 0, "https://", 0, 8)) return null;
        String rest = t.substring(8);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        String authority = rest.substring(0, end);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) return null;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c <= ' ' || c == 0x7F) return null;
        }
        return t;
    }

    private static int parsePort(String v) {
        if (v == null) return -1;
        String t = v.trim();
        if (t.isEmpty() || t.length() > 5) return -1;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) < '0' || t.charAt(i) > '9') return -1;
        }
        int port = Integer.parseInt(t);
        return port >= 1 && port <= 65535 ? port : -1;
    }

    private static String first(Map<String, String> p, String a, String b) {
        String v = p.get(a);
        return v != null ? v : p.get(b);
    }

    private static String value(Map<String, String> p, String k) {
        String v = p.get(k);
        return v == null ? "" : v.trim();
    }
}
