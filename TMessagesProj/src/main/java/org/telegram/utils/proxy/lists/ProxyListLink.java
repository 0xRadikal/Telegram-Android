package org.telegram.utils.proxy.lists;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A list link (SPEC §3): tg://proxylist?… , tg:proxylist?… , https://t.me|telegram.me|telegram.dog/proxylist?…
 * with exactly one source: url (https), channel (public username) or invite (private / Star-subscription channel).
 * Must be checked BEFORE the proxy-link parser (R29).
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

    public static boolean isListLink(String text) {
        return text != null && commandQuery(text.trim()) != null;
    }

    /** @return the link, or null if it is not a list link or is invalid (e.g. two sources, http URL). */
    public static ProxyListLink parse(String text) {
        if (text == null) return null;
        String query = commandQuery(text.trim());
        if (query == null) return null;
        Map<String, String> p = QueryParams.parse(query);
        int sources = (p.containsKey("url") ? 1 : 0) + (p.containsKey("channel") ? 1 : 0) + (p.containsKey("invite") ? 1 : 0);
        if (sources != 1) return null;
        String name = NameSanitizer.sanitize(p.get("name"), Limits.MAX_NAME_CODE_POINTS);
        if (p.containsKey("url")) {
            String url = ProxyLink.validHttpsUrl(p.get("url"));
            if (url == null || normalizeUrl(url) == null) return null;   // no identity, no duplicate check: invalid
            return new ProxyListLink(Source.URL, url, name, ProxyLink.validUsername(p.get("join")));
        }
        if (p.containsKey("channel")) {
            String channel = ProxyLink.validUsername(p.get("channel"));
            return channel == null ? null : new ProxyListLink(Source.CHANNEL, channel, name, null);
        }
        String invite = p.get("invite");
        if (invite == null || !INVITE.matcher(invite).matches()) return null;
        return new ProxyListLink(Source.INVITE, invite, name, null);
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

    /** Exact path match; returns the query (after '?') or null. */
    private static String commandQuery(String s) {
        // Indexes are taken on the original string (lower-casing can change the length of non-ASCII text).
        int offset;
        if (s.regionMatches(true, 0, "tg://", 0, 5)) {
            offset = 5;
        } else if (s.regionMatches(true, 0, "tg:", 0, 3)) {
            offset = 3;
        } else if (s.regionMatches(true, 0, "https://", 0, 8) || s.regionMatches(true, 0, "http://", 0, 7)) {
            int hostStart = s.indexOf("://") + 3;
            int slash = s.indexOf('/', hostStart);
            if (slash < 0) return null;
            String host = s.substring(hostStart, slash);
            if (!host.equalsIgnoreCase("t.me") && !host.equalsIgnoreCase("telegram.me") && !host.equalsIgnoreCase("telegram.dog")) return null;
            offset = slash + 1;
        } else {
            return null;
        }
        int q = s.indexOf('?', offset);
        if (q < 0) return null;
        String path = s.substring(offset, q);
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (!path.equalsIgnoreCase("proxylist")) return null;
        return s.substring(q + 1);
    }
}
