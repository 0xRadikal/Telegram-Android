package org.telegram.utils.proxy.lists;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SPEC §4: detects JSON, Base64 (only if it yields at least one proxy) or plain text, reads meta from body lines
 * and HTTP headers (headers win), applies the entry filters of §5.2 and the per-list cap, and de-duplicates by
 * identity (first wins). Never throws on bad content; only an oversize body is an exception.
 */
public final class ListDocumentParser {
    private ListDocumentParser() {}

    public static final class TooLargeException extends Exception {
        private static final long serialVersionUID = 1L;

        public TooLargeException(int size) {
            super("list body of " + size + " bytes exceeds " + Limits.MAX_BODY_BYTES);
        }
    }

    private static final Pattern META_LINE = Pattern.compile("^#\\s*([A-Za-z0-9-]+)\\s*:\\s*(.*)$");
    private static final Pattern OTHER_SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://.*");
    private static final Pattern COUNTRY = Pattern.compile("[A-Za-z]{2}");
    private static final List<String> REPEATABLE = java.util.Arrays.asList("profile-related", "profile-mirror", "profile-featured");
    private static final List<String> KNOWN = java.util.Arrays.asList(
            "profile-title", "profile-update-interval", "profile-channel", "support-url", "profile-web-page-url",
            "announce", "subscription-userinfo", "profile-tested-from", "profile-report-bot", "profile-related",
            "profile-mirror", "profile-audience", "profile-featured", "profile-promote-bot", "profile-personal",
            "profile-version");

    /**
     * @param body    the response body, already decompressed
     * @param headers response headers (name → values); may be null
     */
    public static ListDocument parse(byte[] body, Map<String, List<String>> headers) throws TooLargeException {
        if (body.length > Limits.MAX_BODY_BYTES) {
            throw new TooLargeException(body.length);
        }
        String text = utf8(body);
        if (!text.isEmpty() && text.charAt(0) == '﻿') {
            text = text.substring(1);
        }
        String trimmed = text.trim();
        ListDocument doc;
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            doc = parseJson(trimmed);
        } else {
            doc = null;
            if (Base64Lite.looksLikeBase64(trimmed)) {
                byte[] decoded = Base64Lite.decode(trimmed);
                if (decoded != null) {
                    ListDocument b = parseText(utf8(decoded));
                    if (b.isUsable()) {
                        b.format = ListDocument.Format.BASE64;
                        doc = b;
                    }
                }
            }
            if (doc == null) {
                doc = parseText(text);
            }
        }
        applyHeaders(doc, headers);
        return doc;
    }

    // ---------------------------------------------------------------- text

    static ListDocument parseText(String text) {
        ListDocument doc = new ListDocument();
        Map<String, List<String>> meta = new LinkedHashMap<>();
        Map<String, ListDocument.Entry> byId = new LinkedHashMap<>();
        for (String raw : text.split("\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.length() > Limits.MAX_LINE_CHARS) { doc.skippedInvalid++; continue; }
            if (line.startsWith("#")) {
                Matcher m = META_LINE.matcher(line);
                if (m.matches()) {
                    String key = m.group(1).toLowerCase(Locale.ROOT);
                    if (KNOWN.contains(key)) {
                        List<String> values = meta.get(key);
                        if (values == null) { values = new java.util.ArrayList<>(); meta.put(key, values); }
                        values.add(m.group(2).trim());
                    }
                }
                continue; // other '#' lines are comments
            }
            ProxyLink link = ProxyLink.parse(line);
            if (link != null) {
                addEntry(doc, byId, new ListDocument.Entry(link));
            } else if (ProxyListLink.isListLink(line) || isOtherAppLink(line)) {
                // other apps' links (vless://, ss://, web pages, …) are skipped without counting (SPEC §4.1)
            } else {
                doc.skippedInvalid++;
            }
        }
        applyMeta(doc, byId, meta);
        finish(doc, byId);
        return doc;
    }

    /** A "scheme://…" line that is not a Telegram proxy link (vless://, ss://, web pages, tg://resolve, …). */
    private static boolean isOtherAppLink(String line) {
        if (!OTHER_SCHEME.matcher(line).matches()) return false;
        // A proxy-shaped link that failed ProxyLink.parse is a broken proxy link: counted, not silent.
        return ProxyLink.typeOf(line.toLowerCase(Locale.ROOT)) == null;
    }

    // ---------------------------------------------------------------- JSON

    static ListDocument parseJson(String text) {
        ListDocument doc = new ListDocument();
        doc.format = ListDocument.Format.JSON;
        Object root;
        try {
            root = MiniJson.parse(text);
        } catch (MiniJson.ParseException e) {
            doc.invalidJson = true;
            return doc;
        }
        List<?> proxies;
        Map<String, List<String>> meta = new LinkedHashMap<>();
        if (root instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) root;
            putMeta(meta, "profile-version", num(m.get("version")));
            putMeta(meta, "profile-title", str(m.get("title")));
            putMeta(meta, "profile-channel", str(m.get("channel")));
            putMeta(meta, "profile-update-interval", num(m.get("update_interval")));
            putMeta(meta, "support-url", str(m.get("support_url")));
            putMeta(meta, "profile-web-page-url", str(m.get("web_page_url")));
            putMeta(meta, "announce", str(m.get("announce")));
            if (num(m.get("expire")) != null) putMeta(meta, "subscription-userinfo", "expire=" + num(m.get("expire")));
            putMeta(meta, "profile-tested-from", str(m.get("tested_from")));
            putMeta(meta, "profile-report-bot", str(m.get("report_bot")));
            putMeta(meta, "profile-promote-bot", str(m.get("promote_bot")));
            if (Boolean.TRUE.equals(m.get("personal"))) putMeta(meta, "profile-personal", "1");
            if (m.get("mirrors") instanceof List) {
                for (Object o : (List<?>) m.get("mirrors")) putMeta(meta, "profile-mirror", str(o));
            }
            if (m.get("related") instanceof List) {
                for (Object o : (List<?>) m.get("related")) {
                    if (o instanceof Map) {
                        String t = str(((Map<?, ?>) o).get("title")), u = str(((Map<?, ?>) o).get("url"));
                        if (t != null && u != null) putMeta(meta, "profile-related", t + " | " + u);
                    }
                }
            }
            if (m.get("audience") instanceof Map) {
                Map<?, ?> a = (Map<?, ?>) m.get("audience");
                putMeta(meta, "profile-audience", "users=" + num(a.get("users")) + "; active7d=" + num(a.get("active7d"))
                        + "; as_of=" + num(a.get("as_of")));
            }
            proxies = m.get("proxies") instanceof List ? (List<?>) m.get("proxies") : Collections.emptyList();
        } else {
            proxies = (List<?>) root;
        }
        Map<String, ListDocument.Entry> byId = new LinkedHashMap<>();
        for (Object o : proxies) {
            if (!(o instanceof Map)) { doc.skippedInvalid++; continue; }
            ListDocument.Entry e = jsonEntry((Map<?, ?>) o);
            if (e == null) { doc.skippedInvalid++; continue; }
            addEntry(doc, byId, e);
        }
        applyMeta(doc, byId, meta);
        finish(doc, byId);
        return doc;
    }

    private static ListDocument.Entry jsonEntry(Map<?, ?> m) {
        ProxyLink link;
        Map<String, String> overrides = new HashMap<>();
        if (str(m.get("name")) != null) overrides.put("name", str(m.get("name")));
        if (str(m.get("channel")) != null) overrides.put("channel", str(m.get("channel")));
        if (m.get("link") instanceof String) {
            ProxyLink fromLink = ProxyLink.parse((String) m.get("link"));
            if (fromLink == null) return null;
            if (overrides.isEmpty()) {
                link = fromLink;
            } else {
                // Explicit JSON fields win over the parameters inside "link".
                Map<String, String> p = new HashMap<>();
                p.put("server", fromLink.server);
                p.put("port", Integer.toString(fromLink.port));
                p.put("user", fromLink.user);
                p.put("pass", fromLink.pass);
                p.put("secret", fromLink.secret);
                if (fromLink.name != null) p.put("name", fromLink.name);
                if (fromLink.channel != null) p.put("channel", fromLink.channel);
                if (fromLink.list != null) p.put("list", fromLink.list);
                p.putAll(overrides);
                link = ProxyLink.fromParams(fromLink.type, p);
            }
        } else {
            String type = str(m.get("type"));
            String secret = str(m.get("secret"));
            ProxyLink.Type t;
            if ("web".equalsIgnoreCase(type)) t = ProxyLink.Type.WEB;
            else if ("socks5".equalsIgnoreCase(type)) t = ProxyLink.Type.SOCKS5;
            else t = (secret != null && !secret.isEmpty()) ? ProxyLink.Type.MTPROTO : ProxyLink.Type.SOCKS5;
            Map<String, String> p = new HashMap<>(overrides);
            if (str(m.get("server")) != null) p.put("server", str(m.get("server")));
            if (num(m.get("port")) != null) p.put("port", num(m.get("port")));
            else if (str(m.get("port")) != null) p.put("port", str(m.get("port")));
            if (str(m.get("user")) != null) p.put("user", str(m.get("user")));
            if (str(m.get("pass")) != null) p.put("pass", str(m.get("pass")));
            if (secret != null) p.put("secret", secret);
            link = ProxyLink.fromParams(t, p);
        }
        if (link == null) return null;
        ListDocument.Entry e = new ListDocument.Entry(link);
        String country = str(m.get("country"));
        if (country != null && COUNTRY.matcher(country).matches()) e.country = country.toUpperCase(Locale.ROOT);
        Object up = m.get("uptime");
        if (up instanceof Number && ((Number) up).doubleValue() >= 0 && ((Number) up).doubleValue() <= 1) e.uptime = ((Number) up).doubleValue();
        Long checks = longOf(m.get("checks"));
        if (checks != null && checks >= 0 && checks <= Integer.MAX_VALUE) e.checks = checks.intValue();
        Long rtt = longOf(m.get("rtt_ms"));
        if (rtt != null && rtt >= 0 && rtt <= 600_000) e.rttMs = rtt.intValue();
        Long testedAt = longOf(m.get("tested_at"));
        if (testedAt != null && testedAt >= 0) e.testedAt = testedAt;
        if (m.get("placement") instanceof Map) {
            Map<?, ?> pl = (Map<?, ?>) m.get("placement");
            Long rank = longOf(pl.get("rank")), from = longOf(pl.get("from")), until = longOf(pl.get("until"));
            if (rank != null && rank >= 1 && rank <= Limits.MAX_PLACEMENTS && from != null && until != null && from < until) {
                e.placement = new ListDocument.Placement(rank.intValue(), from, until, ProxyLink.validUsername(str(pl.get("sponsor"))));
            }
        }
        return e;
    }

    // ---------------------------------------------------------------- shared

    private static void addEntry(ListDocument doc, Map<String, ListDocument.Entry> byId, ListDocument.Entry e) {
        if (IpLiteralPolicy.isForbidden(hostOf(e.link))) { doc.filteredUnsafe++; return; }
        String id = e.identity();
        if (byId.containsKey(id)) return;                         // duplicates: first wins
        if (byId.size() >= Limits.MAX_ENTRIES_PER_LIST) { doc.truncated = true; return; }
        byId.put(id, e);
    }

    static String hostOf(ProxyLink link) {
        if (link.type == ProxyLink.Type.WEB) {
            int slash = link.server.indexOf('/');
            return slash >= 0 ? link.server.substring(0, slash) : link.server;
        }
        return link.server;
    }

    private static void finish(ListDocument doc, Map<String, ListDocument.Entry> byId) {
        int i = 0;
        for (ListDocument.Entry e : byId.values()) {
            e.position = i++;
            doc.entries.add(e);
        }
    }

    private static void applyHeaders(ListDocument doc, Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) return;
        Map<String, List<String>> meta = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> h : headers.entrySet()) {
            if (h.getKey() == null || h.getValue() == null) continue;
            String key = h.getKey().toLowerCase(Locale.ROOT);
            if (KNOWN.contains(key) && !key.equals("profile-featured")) { // placements only from the body
                List<String> values = new java.util.ArrayList<>();
                for (String v : h.getValue()) if (v != null) values.add(v.trim());
                meta.put(key, values);
            }
        }
        applyMetaValues(doc.meta, meta, true);
    }

    private static void applyMeta(ListDocument doc, Map<String, ListDocument.Entry> byId, Map<String, List<String>> meta) {
        applyMetaValues(doc.meta, meta, false);
        List<String> featured = meta.get("profile-featured");
        if (featured == null) return;
        boolean[] rankTaken = new boolean[Limits.MAX_PLACEMENTS + 1];
        for (String v : featured) {
            String[] parts = v.split("\\|", -1);
            if (parts.length != 4) continue;
            Long rank = parseLong(parts[0].trim()), from = parseLong(parts[1].trim()), until = parseLong(parts[2].trim());
            ProxyLink link = ProxyLink.parse(parts[3].trim());
            if (rank == null || rank < 1 || rank > Limits.MAX_PLACEMENTS || from == null || until == null || from >= until || link == null) continue;
            if (rankTaken[rank.intValue()]) continue;
            ListDocument.Entry e = byId.get(link.identity());
            if (e == null) {                                     // a featured entry is also an ordinary entry
                addEntry(doc, byId, new ListDocument.Entry(link));
                e = byId.get(link.identity());
                if (e == null) continue;                         // filtered or over the cap
            }
            if (e.placement != null) continue;
            e.placement = new ListDocument.Placement(rank.intValue(), from, until, null);
            rankTaken[rank.intValue()] = true;
        }
    }

    /** @param replace true for headers: a key present in the headers replaces the body value(s). */
    private static void applyMetaValues(ListDocument.Meta m, Map<String, List<String>> meta, boolean replace) {
        for (Map.Entry<String, List<String>> kv : meta.entrySet()) {
            String key = kv.getKey();
            List<String> values = kv.getValue();
            if (values.isEmpty()) continue;
            String v = values.get(0);
            switch (key) {
                case "profile-title": m.title = NameSanitizer.sanitize(maybeBase64(v), Limits.MAX_NAME_CODE_POINTS); break;
                case "profile-update-interval": {
                    Long h = parseLong(v);
                    if (h != null) m.updateIntervalHours = (int) Math.max(Limits.MIN_UPDATE_HOURS, Math.min(Limits.MAX_UPDATE_HOURS, h));
                    break;
                }
                case "profile-channel": m.channel = ProxyLink.validUsername(v); break;
                case "support-url": m.supportUrl = ProxyLink.validHttpsUrl(v); break;
                case "profile-web-page-url": m.webPageUrl = ProxyLink.validHttpsUrl(v); break;
                case "announce": m.announce = NameSanitizer.sanitize(maybeBase64(v), Limits.MAX_ANNOUNCE_CODE_POINTS); break;
                case "subscription-userinfo": {
                    Long expire = field(v, "expire");
                    m.expireAt = expire != null && expire > 0 ? expire : null;
                    break;
                }
                case "profile-tested-from": m.testedFrom = COUNTRY.matcher(v).matches() ? v.toUpperCase(Locale.ROOT) : null; break;
                case "profile-report-bot": m.reportBot = ProxyLink.validUsername(v); break;
                case "profile-promote-bot": m.promoteBot = ProxyLink.validUsername(v); break;
                case "profile-personal": m.personal = v.equals("1") || v.equalsIgnoreCase("true"); break;
                case "profile-version": { Long ver = parseLong(v); m.version = ver == null ? null : ver.intValue(); break; }
                case "profile-audience": {
                    m.audienceUsers = nonNegative(field(v, "users"));
                    m.audienceActive7d = nonNegative(field(v, "active7d"));
                    m.audienceAsOf = nonNegative(field(v, "as_of"));
                    break;
                }
                case "profile-mirror": {
                    if (replace) m.mirrors.clear();
                    for (String one : values) {
                        String url = ProxyLink.validHttpsUrl(one);
                        if (url != null && m.mirrors.size() < Limits.MAX_MIRRORS && !m.mirrors.contains(url)) m.mirrors.add(url);
                    }
                    break;
                }
                case "profile-related": {
                    if (replace) m.related.clear();
                    for (String one : values) {
                        int bar = one.lastIndexOf('|');
                        if (bar <= 0) continue;
                        String title = NameSanitizer.sanitize(one.substring(0, bar), Limits.MAX_NAME_CODE_POINTS);
                        String url = ProxyLink.validHttpsUrl(one.substring(bar + 1).trim());
                        if (title != null && url != null && m.related.size() < Limits.MAX_RELATED) m.related.add(new ListDocument.Related(title, url));
                    }
                    break;
                }
                default:
                    break;
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void putMeta(Map<String, List<String>> meta, String key, String value) {
        if (value == null) return;
        List<String> values = meta.get(key);
        if (values == null) { values = new java.util.ArrayList<>(); meta.put(key, values); }
        values.add(value);
    }

    private static String maybeBase64(String v) {
        if (v.regionMatches(true, 0, "base64:", 0, 7)) {
            byte[] b = Base64Lite.decode(v.substring(7).trim());
            return b == null ? null : utf8(b);
        }
        return v;
    }

    private static Long field(String v, String name) {
        for (String part : v.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(name)) return parseLong(part.substring(eq + 1).trim());
        }
        return null;
    }

    private static Long nonNegative(Long v) {
        return v != null && v >= 0 ? v : null;
    }

    private static Long parseLong(String s) {
        if (s == null || s.isEmpty() || s.length() > 18) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9') && !(i == 0 && c == '-' && s.length() > 1)) return null;
        }
        return Long.parseLong(s);
    }

    private static Long longOf(Object o) {
        if (o instanceof Long) return (Long) o;
        if (o instanceof Double) {
            double d = (Double) o;
            if (d == Math.rint(d) && Math.abs(d) < 9e15) return (long) d;
        }
        if (o instanceof String) return parseLong(((String) o).trim());
        return null;
    }

    private static String num(Object o) {
        Long l = longOf(o instanceof String ? null : o);
        return l == null ? null : Long.toString(l);
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : null;
    }

    private static String utf8(byte[] b) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException impossibleWithReplace) {
            return "";
        }
    }
}
