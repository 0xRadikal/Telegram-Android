package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A proxy link (SPEC §2): tg://proxy | tg://socks | tg://webproxy, the tg: short forms, and
 * https://t.me | telegram.me | telegram.dog /proxy | /socks | /webproxy.
 * Paths are matched EXACTLY (the current client matches by prefix). A proxy link that starts with {@code list}, or has
 * {@code list} and no server, is a list link (ProxyListLink, SPEC §3); otherwise, with a server, {@code list} names the
 * list the proxy comes from (SPEC §2).
 * On Android the adapter still builds the real ProxySettings with ProxySettings.fromUri; this class only
 * classifies the link, reads the new metadata (name, channel, list) and gives the identity used in tests.
 */
public final class ProxyLink {

    public enum Type { MTPROTO, SOCKS5, WEB }

    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,32}");
    /** Same rules as the app's ProxySettings (13.4.4): WEB_PROXY_PATH_PATTERN, WEB_PROXY_MARKED_SECRET_PATTERN. */
    private static final Pattern WEB_PATH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*(/[A-Za-z0-9][A-Za-z0-9_-]*)*");
    private static final Pattern WEB_MARKED_SECRET = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int WEB_PATH_SECRET_MARKER = 0x70;

    public final Type type;
    public final String server;
    public final int port;          // 0 for WEB
    public final String user;       // "" unless SOCKS5
    public final String pass;       // "" unless SOCKS5
    public final String secret;     // "" for SOCKS5
    public final String name;       // sanitized, or null
    public final String channel;    // syntax-checked username, or null
    public final String list;       // the https URL of the list it comes from, or null (SPEC §2, §3)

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
        Map<String, String> p = QueryParams.parse(s.substring(q + 1));
        if (type == Type.MTPROTO && ProxyListLink.startsWithList(p)) {
            // A list's link that carries one of its proxies (SPEC §3): its name is the list's title, not the proxy's.
            p.remove("name");
            p.remove("channel");
        }
        return fromParams(type, p);
    }

    /** The parameters that make a link a proxy's (or a list's): a link with one of them is never a username's. */
    private static final String[] PROXY_FIELDS = {"server", "host", "port", "secret", "user", "pass", "list"};

    /**
     * True for a proxy link's form (tg://proxy, t.me/proxy, and the socks and webproxy paths) with one of a proxy's
     * fields, valid or not (REVIEW R180). A client that finds no valid proxy in it says the link is invalid, as Telegram
     * Desktop does; the other clients open the path as a username, and {@code proxy} is a person's (R177).
     */
    public static boolean hasProxyFields(String text) {
        if (text == null) return false;
        String s = text.trim();
        if (typeOf(s) == null) return false;
        Map<String, String> p = QueryParams.parse(s.substring(s.indexOf('?') + 1));
        for (String k : PROXY_FIELDS) {
            if (p.containsKey(k)) return true;
        }
        return false;
    }

    /**
     * A proxy link anywhere in a text: tg://proxy?…, tg:proxy?…, https://t.me/proxy?… (also without "https://"), and
     * the socks and webproxy forms. Whitespace, quotes and brackets end a link; a host must start a word.
     */
    private static final Pattern IN_TEXT = Pattern.compile(
            "(?i)(?<![A-Za-z0-9.\\-])(?:tg:(?://)?|(?:https?://)?(?:t\\.me|telegram\\.me|telegram\\.dog)/)(?:proxy|socks|webproxy)/?\\?[^\\s<>\"'(){}\\[\\]]+");

    /**
     * Every distinct proxy link in a text, in order, at most {@code max} (R141: a pasted message or a list of links,
     * also with words around them). Sentence punctuation after a link is not part of it. A link to the same proxy
     * (same identity) counts once, the first one wins. Links that do not parse are skipped.
     */
    public static List<ProxyLink> findAll(String text, int max) {
        List<ProxyLink> out = new ArrayList<>();
        if (text == null || max <= 0) return out;
        Set<String> seen = new HashSet<>();
        Matcher m = IN_TEXT.matcher(text);
        while (m.find() && out.size() < max) {
            String token = m.group();
            int end = token.length();
            while (end > 0 && ".,;:!".indexOf(token.charAt(end - 1)) >= 0) end--;
            token = token.substring(0, end);
            if (!token.regionMatches(true, 0, "tg:", 0, 3) && !token.regionMatches(true, 0, "http", 0, 4)) {
                token = "https://" + token;
            }
            ProxyLink link = parse(token);
            if (link != null && seen.add(link.identity())) out.add(link);
        }
        return out;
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
            // Mirrors ProxySettings (13.4.4): the host is lower-cased, the path is kept exactly; without a path the
            // secret is 32 hex digits (or "dd" + 32); with a path it is a case-sensitive Base64url "marked" secret
            // whose decoded hex is the identity. Lower-casing a marked secret would corrupt it.
            int slash = server.indexOf('/');
            String host = slash >= 0 ? server.substring(0, slash) : server;
            String path = slash >= 0 ? server.substring(slash + 1) : null;
            if (host.isEmpty() || host.indexOf(':') >= 0 || host.indexOf('?') >= 0 || host.indexOf('#') >= 0) {
                return null;
            }
            if (path != null && (path.length() > 128 || !WEB_PATH.matcher(path).matches())) {
                return null;
            }
            server = host.toLowerCase(Locale.ROOT) + (path == null ? "" : "/" + path);
            secret = path == null ? webHexSecret(value(p, "secret")) : decodeMarkedWebSecret(value(p, "secret"));
            if (secret == null) {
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
        // §2/§3: the list this proxy comes from. Lists at an https address only: a t.me reference names a channel
        // source (E1), which this version does not add.
        ProxyListLink fromList = ProxyListLink.fromReference(p.get("list"), null, null);
        String list = fromList != null && fromList.source == ProxyListLink.Source.URL ? fromList.value : null;
        return new ProxyLink(type, server, port, user, pass, secret, name, channel, list);
    }

    /**
     * A copy with other metadata (JSON fields that override the link's own name / channel, SPEC §4.2).
     * A non-null argument replaces the value and is sanitized / checked as in {@link #fromParams}; null keeps it.
     * The proxy fields are copied as they are: running them through fromParams again would re-normalize already
     * normalized values (a path WEB proxy's secret is stored decoded, as hex, and is not a valid link secret).
     */
    public ProxyLink withMeta(String rawName, String rawChannel) {
        String n = rawName != null ? NameSanitizer.sanitize(rawName, Limits.MAX_NAME_CODE_POINTS) : name;
        String c = rawChannel != null ? validUsername(rawChannel) : channel;
        return new ProxyLink(type, server, port, user, pass, secret, n, c, list);
    }

    /** The same proxy without metadata (no name, channel or list). */
    ProxyLink bare() {
        return new ProxyLink(type, server, port, user, pass, secret, null, null, null);
    }

    /**
     * The proxy as a canonical tg:// link without metadata, for building the app's own proxy settings from it
     * exactly as if the link were tapped (IMPLEMENTATION.md §5). Values are percent-encoded (UTF-8, RFC 3986).
     * A path WEB proxy gets its secret back in the marked Base64url form that such links use.
     */
    public String settingsLink() {
        return (type == Type.SOCKS5 ? "tg://socks?" : type == Type.WEB ? "tg://webproxy?" : "tg://proxy?") + query();
    }

    /** The proxy's own parameters, as its link carries them: server, then port, user, pass and secret where set. */
    String query() {
        StringBuilder b = new StringBuilder();
        b.append("server=").append(QueryParams.encode(server));
        if (type != Type.WEB) b.append("&port=").append(port);
        if (!user.isEmpty()) b.append("&user=").append(QueryParams.encode(user));
        if (!pass.isEmpty()) b.append("&pass=").append(QueryParams.encode(pass));
        if (!secret.isEmpty()) {
            boolean marked = type == Type.WEB && server.indexOf('/') >= 0;
            b.append("&secret=").append(QueryParams.encode(marked ? encodeMarkedWebSecret(secret) : secret));
        }
        return b.toString();
    }

    /**
     * Whether an MTProxy secret, as links carry it, asks for fake-TLS. As tgnet decides it (ConnectionsManager.cpp
     * decodeSecret, ConnectionSocket.cpp openConnection): hex if every character is a hex digit, else Base64; then
     * more than 17 bytes, the first one 0xEE (16 bytes of key follow, and a domain). Such a connection starts with a
     * TLS hello each way (measured: 1.8 KB up, 1.5 to 7.5 KB down) before the first request.
     */
    public static boolean isFakeTls(String secret) {
        if (secret == null) return false;
        boolean hex = true;
        for (int i = 0; hex && i < secret.length(); i++) hex = secret.charAt(i) < 128 && Character.digit(secret.charAt(i), 16) >= 0;
        if (hex) return secret.length() / 2 > 17 && secret.regionMatches(true, 0, "ee", 0, 2);
        byte[] bytes = Base64Lite.decode(secret);
        return bytes != null && bytes.length > 17 && (bytes[0] & 0xff) == 0xEE;
    }

    /** Inverse of {@link #decodeMarkedWebSecret}: Base64url (no padding) of 0x70 followed by the secret's bytes. */
    static String encodeMarkedWebSecret(String hex) {
        byte[] b = new byte[hex.length() / 2 + 1];
        b[0] = (byte) WEB_PATH_SECRET_MARKER;
        for (int i = 1; i < b.length; i++) {
            b[i] = (byte) ((Character.digit(hex.charAt(2 * i - 2), 16) << 4) | Character.digit(hex.charAt(2 * i - 1), 16));
        }
        return Base64Lite.encodeUrlNoPadding(b);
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

    /** 32 hex digits, or "dd" + 32 hex digits; lower-cased. Null if neither. */
    static String webHexSecret(String v) {
        if (v == null) return null;
        int from;
        if (v.length() == 32) from = 0;
        else if (v.length() == 34 && v.regionMatches(true, 0, "dd", 0, 2)) from = 2;
        else return null;
        for (int i = from; i < v.length(); i++) {
            if (Character.digit(v.charAt(i), 16) < 0) return null;
        }
        return v.toLowerCase(Locale.ROOT);
    }

    /** Base64url (no padding, canonical) of 0x70 followed by the secret's bytes; returns the secret as hex, or null. */
    static String decodeMarkedWebSecret(String v) {
        if (v == null || !WEB_MARKED_SECRET.matcher(v).matches()) return null;
        byte[] marked = Base64Lite.decode(v);
        if (marked == null || marked.length < 17 || (marked[0] & 0xff) != WEB_PATH_SECRET_MARKER) return null;
        if (!Base64Lite.encodeUrlNoPadding(marked).equals(v)) return null;   // non-canonical encodings are rejected
        StringBuilder hex = new StringBuilder((marked.length - 1) * 2);
        for (int i = 1; i < marked.length; i++) {
            hex.append(Character.forDigit((marked[i] >> 4) & 0xf, 16)).append(Character.forDigit(marked[i] & 0xf, 16));
        }
        return webHexSecret(hex.toString());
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
