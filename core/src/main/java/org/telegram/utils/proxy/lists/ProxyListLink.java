package org.telegram.utils.proxy.lists;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A list link (SPEC §3, v2.6): Telegram's own proxy link, carrying a list. {@code list} is its FIRST parameter, and
 * after the list's own parameters it may carry one proxy from the list, for clients without lists:
 * <pre>
 *   https://t.me/proxy?list=&lt;ref&gt;[&amp;join=…][&amp;name=…]&amp;server=…&amp;port=…&amp;secret=…   (what the app shares)
 *   tg://proxy?list=&lt;ref&gt;[&amp;join=…][&amp;name=…]                                     (no proxy to carry)
 * </pre>
 * A proxy link with {@code list} and no server is a list link as well (the v2.5 form; still read, never made). A proxy
 * link whose first parameter is not {@code list} and that has a server is a proxy that names its list (ProxyLink, §2).
 * <p>
 * Why the proxy rides along (REVIEW R177): {@code @proxy} is a person's username. Clients without lists open
 * {@code t.me/proxy?…} without a server as that username (Android {@code LaunchActivity}, iOS {@code UrlHandling}), so
 * a list link without a proxy would send their users to that person. With a server, every client reads the link as
 * that proxy, by its parameter names, in any order, and ignores {@code list} and {@code name}. Not a path of its own
 * (R176): every {@code t.me/<word>} is a username, which someone may own ({@code t.me/proxylist} was sold on Fragment).
 * <p>
 * {@code list} says where the list lives, as one URL: an https URL of a list document (Source.URL);
 * {@code t.me/<username>} or {@code t.me/s/<username>}, a public channel's posts (Source.CHANNEL); or
 * {@code t.me/+<hash>} or {@code t.me/joinchat/<hash>}, a private or paid channel (Source.INVITE). telegram.me and
 * telegram.dog are the same as t.me.
 */
public final class ProxyListLink {

    public enum Source { URL, CHANNEL, INVITE }

    private static final Pattern INVITE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    public final Source source;
    public final String value;   // the https URL, the username, or the invite hash
    public final String name;    // suggested title, sanitized, or null
    public final String join;    // "Also join" hint (open lists only), or null
    /** One proxy from the list, for clients without lists: an MTProxy with a secret and no metadata, or null. */
    public final ProxyLink proxy;

    private ProxyListLink(Source source, String value, String name, String join, ProxyLink proxy) {
        this.source = source;
        this.value = value;
        this.name = name;
        this.join = join;
        this.proxy = proxy;
    }

    /**
     * True for a proxy link (path {@code proxy}) whose first parameter is {@code list}, or that has {@code list} and no
     * server. Such a link is handled as a list link even when its list is invalid, so that it is not taken for a broken
     * proxy.
     */
    public static boolean isListLink(String text) {
        return listQuery(text) != null;
    }

    /** @return the link, with the proxy it carries (if any), or null if it is not a list link or its list is invalid. */
    public static ProxyListLink parse(String text) {
        Map<String, String> p = listQuery(text);
        if (p == null) return null;
        ProxyListLink l = fromReference(p.get("list"), p.get("name"), p.get("join"));
        return l == null ? null : l.withProxy(carriedProxy(p));
    }

    /** True if a proxy link's parameters start with {@code list}: it is the list's link, not a proxy's (SPEC §3). */
    static boolean startsWithList(Map<String, String> params) {
        return !params.isEmpty() && "list".equals(params.keySet().iterator().next());
    }

    /**
     * The list that a {@code list} value names, with an optional suggested title and "Also join" hint; null if the
     * value is not a valid list reference. A proxy link's own {@code list} is read with this too (ProxyLink).
     */
    public static ProxyListLink fromReference(String reference, String rawName, String rawJoin) {
        if (reference == null) return null;
        String r = reference.trim();
        if (r.isEmpty() || r.length() > Limits.MAX_URL_CHARS) return null;
        String name = NameSanitizer.sanitize(rawName, Limits.MAX_NAME_CODE_POINTS);
        String path = telegramPath(r);
        if (path != null) {
            return channelReference(path, name);
        }
        String url = ProxyLink.validHttpsUrl(r);
        if (url == null || normalizeUrl(url) == null) return null;
        return new ProxyListLink(Source.URL, url, name, ProxyLink.validUsername(rawJoin), null);
    }

    /**
     * What the user typed or pasted where a list is added: a list link as it is; the list of a proxy link that names
     * one; or an http(s) address, read as the list's own address (a t.me address names a channel). Null if none.
     */
    public static ProxyListLink fromText(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (isListLink(t)) return parse(t);
        ProxyLink proxy = ProxyLink.parse(t);
        if (proxy != null) {
            return proxy.list != null ? fromReference(proxy.list, null, null) : null;
        }
        if (t.regionMatches(true, 0, "https://", 0, 8) || t.regionMatches(true, 0, "http://", 0, 7)) {
            return fromReference(t, null, null);
        }
        return null;
    }

    /** The list at an https address, with a suggested title; null if the address is not a valid list URL. */
    public static ProxyListLink ofUrl(String url, String name) {
        ProxyListLink l = fromReference(url, name, null);
        return l != null && l.source == Source.URL ? l : null;
    }

    /**
     * This list with one of its proxies, for clients without lists (SPEC §3, R177). Only an MTProxy with a server, a
     * port and a secret is carried, without its metadata; anything else (null, SOCKS5, WEB) means no proxy.
     */
    public ProxyListLink withProxy(ProxyLink p) {
        boolean usable = p != null && p.type == ProxyLink.Type.MTPROTO && !p.server.isEmpty() && p.port > 0 && !p.secret.isEmpty();
        return new ProxyListLink(source, value, name, join, usable ? p.bare() : null);
    }

    /**
     * The link to share (SPEC §3): {@code list} first, then {@code join} and {@code name}, then the proxy it carries:
     * {@code https://t.me/proxy?list=…&name=…&server=…&port=…&secret=…}. Clients without lists open that proxy. Without
     * a proxy it is {@link #tgLink()}: the https form without a server is never made, because those clients open it as
     * the username {@code proxy}, which is a person's (R177). Values are percent-encoded (UTF-8; a space is %20).
     */
    public String link() {
        return proxy != null ? build("https://t.me/proxy?") : tgLink();
    }

    /**
     * {@code tg://proxy?list=…[&join=…][&name=…]}, with the proxy it carries, if any: for a bot's URL button and the
     * card's own link. A client without lists opens its proxy, or, with none, asks Telegram about the unknown link.
     */
    public String tgLink() {
        return build("tg://proxy?");
    }

    private String build(String prefix) {
        StringBuilder b = new StringBuilder(prefix).append("list=").append(QueryParams.encode(reference()));
        if (join != null) b.append("&join=").append(QueryParams.encode(join));
        if (name != null) b.append("&name=").append(QueryParams.encode(name));
        if (proxy != null) b.append('&').append(proxy.query());
        return b.toString();
    }

    /** The list's reference as {@code list} carries it: its URL, or its channel's t.me address. */
    public String reference() {
        switch (source) {
            case URL: return value;
            case CHANNEL: return "https://t.me/" + value;
            default: return "https://t.me/+" + value;
        }
    }

    /** SPEC §3 list identity. */
    public String identity() {
        switch (source) {
            case URL: return normalizeUrl(value);
            case CHANNEL: return "channel:" + value.toLowerCase(Locale.ROOT);
            default: return "invite:" + value;
        }
    }

    /**
     * Scheme and host lowercased, default port removed, fragment removed, path and query kept exactly.
     * @return null if the URL cannot be parsed.
     */
    public static String normalizeUrl(String url) {
        try {
            URI u = new URI(url);
            if (u.getScheme() == null || u.getRawAuthority() == null || u.getHost() == null) return null;
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort();
            boolean defaultPort = port == -1 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
            StringBuilder b = new StringBuilder(scheme).append("://").append(host);
            if (!defaultPort) b.append(':').append(port);
            b.append(u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath());
            if (u.getRawQuery() != null) b.append('?').append(u.getRawQuery());
            return b.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The query of a list link: a proxy link (path {@code proxy}) that has {@code list} as its first parameter, or
     * {@code list} and no server; null otherwise.
     */
    private static Map<String, String> listQuery(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (ProxyLink.typeOf(s) != ProxyLink.Type.MTPROTO) return null;
        Map<String, String> p = QueryParams.parse(s.substring(s.indexOf('?') + 1));
        if (!p.containsKey("list")) return null;
        if (startsWithList(p)) return p; // the list's link, maybe with one of its proxies (SPEC §3)
        String server = p.get("server") != null ? p.get("server") : p.get("host"); // as ProxyLink reads a server
        if (server != null && !server.trim().isEmpty()) return null; // a proxy that names its list (SPEC §2)
        return p;
    }

    /** The proxy a list link carries: its server (or host), port and secret, as an MTProxy; null if it has none. */
    private static ProxyLink carriedProxy(Map<String, String> p) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String k : new String[] {"server", "host", "port", "secret"}) {
            if (p.containsKey(k)) fields.put(k, p.get(k));
        }
        return ProxyLink.fromParams(ProxyLink.Type.MTPROTO, fields);
    }

    /** The path of an http(s) URL on t.me, telegram.me or telegram.dog (without the leading '/'); null for others. */
    private static String telegramPath(String r) {
        int sep = r.indexOf("://");
        if (sep <= 0) return null;
        String scheme = r.substring(0, sep);
        if (!scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http")) return null;
        String rest = r.substring(sep + 3);
        int slash = rest.indexOf('/');
        String host = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) host = host.substring(4);
        if (!host.equals("t.me") && !host.equals("telegram.me") && !host.equals("telegram.dog")) return null;
        return slash < 0 ? "" : rest.substring(slash + 1);
    }

    /**
     * A channel the list comes from: t.me/<username>, t.me/s/<username>, t.me/+<hash>, t.me/joinchat/<hash>. Any other
     * page (a post, a boost link) has a '/', '?' or '#' left, which neither a username nor an invite hash may contain.
     */
    private static ProxyListLink channelReference(String path, String name) {
        String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        if (p.startsWith("+") || p.regionMatches(true, 0, "joinchat/", 0, 9)) {
            String hash = p.startsWith("+") ? p.substring(1) : p.substring(9);
            return INVITE.matcher(hash).matches() ? new ProxyListLink(Source.INVITE, hash, name, null, null) : null;
        }
        if (p.regionMatches(true, 0, "s/", 0, 2)) p = p.substring(2); // the channel's web preview
        String username = ProxyLink.validUsername(p);
        return username != null ? new ProxyListLink(Source.CHANNEL, username, name, null, null) : null;
    }
}
