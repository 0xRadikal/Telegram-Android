package org.telegram.utils.proxy.lists;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A list link (SPEC §3, v2.5): Telegram's own proxy link, carrying a list instead of a proxy:
 * {@code tg://proxy?list=…}, {@code tg:proxy?list=…}, {@code https://t.me|telegram.me|telegram.dog/proxy?list=…},
 * without a server. A proxy link that has a server as well is a proxy that names its list (ProxyLink, SPEC §2).
 * <p>
 * Why not a path of its own (REVIEW R176): every {@code t.me/<word>} is a username, which someone may own. The
 * earlier {@code t.me/proxylist} was sold on Fragment on 2026-06-29, and clients without lists open a username link.
 * {@code proxy} is Telegram's own path: no one can own it, and every client already hands it to its proxy code.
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

    private ProxyListLink(Source source, String value, String name, String join) {
        this.source = source;
        this.value = value;
        this.name = name;
        this.join = join;
    }

    /**
     * True for a proxy link (path {@code proxy}) that carries a list and no proxy server. Such a link is handled as a
     * list link even when its list is invalid, so that it is not taken for a broken proxy.
     */
    public static boolean isListLink(String text) {
        return listQuery(text) != null;
    }

    /** @return the link, or null if it is not a list link or its list is invalid. */
    public static ProxyListLink parse(String text) {
        Map<String, String> p = listQuery(text);
        return p == null ? null : fromReference(p.get("list"), p.get("name"), p.get("join"));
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
        return new ProxyListLink(Source.URL, url, name, ProxyLink.validUsername(rawJoin));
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
     * The link to share (SPEC §3): {@code https://t.me/proxy?list=…} (https) or {@code tg://proxy?list=…}, then
     * {@code join}, then {@code name} last (SPEC §2, sender rule 2). Values are percent-encoded (UTF-8; a space is %20).
     */
    public String link(boolean https) {
        StringBuilder b = new StringBuilder(https ? "https://t.me/proxy?list=" : "tg://proxy?list=");
        b.append(QueryParams.encode(reference()));
        if (join != null) b.append("&join=").append(QueryParams.encode(join));
        if (name != null) b.append("&name=").append(QueryParams.encode(name));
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

    /** The query of a proxy link (path {@code proxy}) that has {@code list} and no server; null otherwise. */
    private static Map<String, String> listQuery(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (ProxyLink.typeOf(s) != ProxyLink.Type.MTPROTO) return null;
        Map<String, String> p = QueryParams.parse(s.substring(s.indexOf('?') + 1));
        if (!p.containsKey("list")) return null;
        String server = p.get("server") != null ? p.get("server") : p.get("host"); // as ProxyLink reads a server
        if (server != null && !server.trim().isEmpty()) return null; // a proxy that names its list (SPEC §2)
        return p;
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
            return INVITE.matcher(hash).matches() ? new ProxyListLink(Source.INVITE, hash, name, null) : null;
        }
        if (p.regionMatches(true, 0, "s/", 0, 2)) p = p.substring(2); // the channel's web preview
        String username = ProxyLink.validUsername(p);
        return username != null ? new ProxyListLink(Source.CHANNEL, username, name, null) : null;
    }
}
