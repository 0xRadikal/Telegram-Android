package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * M5 part 2, H11 (SPEC §12.1 to §12.3): the Proxy List card that a post with a list link gets, tier A. The card is
 * built from the link and from who posted it, nothing else: drawing it never fetches the list or checks a proxy.
 */
public final class ProxyListCard {
    private ProxyListCard() {}

    /**
     * The link a card is drawn for: the first list link, in the order the post carries them, whose source is a URL.
     * H11 covers open lists; a channel or invite source (E1, E13) stays a plain link. A link the server found in the
     * text may have no scheme ("t.me/proxy?list=…"); it is read as https. A list link that carries one of its proxies
     * (it starts with {@code list}) gets a card; a proxy link that names its list (it starts with its server) is a
     * proxy, not a list: it gets no card (SPEC §3, §12.3).
     */
    public static ProxyListLink cardLink(Iterable<String> urls) {
        if (urls == null) return null;
        for (String u : urls) {
            if (u == null) continue;
            String s = u.trim();
            if (!hasScheme(s)) s = "https://" + s;
            ProxyListLink link = ProxyListLink.parse(s);
            if (link != null && link.source == ProxyListLink.Source.URL) return link;
        }
        return null;
    }

    /**
     * True if the text starts with a URI scheme and its ':' ("tg:", "https:"): a letter, then letters, digits, '+', '-'
     * or '.'. "t.me/proxy?list=https://…" has none, although "://" is in it (REVIEW R179: an unencoded list address).
     */
    static boolean hasScheme(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            if (c == ':') return i > 0;
            if (!letter && (i == 0 || !((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.'))) return false;
        }
        return false;
    }

    /** True if the text may hold a list link (it has "list="): a cheap test before parsing, for every message drawn. */
    public static boolean mayBeListLink(String url) {
        if (url == null) return false;
        for (int i = url.length() - 5; i >= 0; i--) {
            if (url.regionMatches(true, i, "list=", 0, 5)) return true;
        }
        return false;
    }

    /** The card's title: the name the link gives, else the list's host (§12.1: only what the post carries). */
    public static String title(ProxyListLink link) {
        if (link == null) return null;
        return link.name != null && !link.name.isEmpty() ? link.name : host(link.value);
    }

    /** The host of an https URL, lower case; null if there is none. */
    public static String host(String url) {
        String n = ProxyListLink.normalizeUrl(url);
        if (n == null) return null;
        int start = n.indexOf("://") + 3;
        int end = start;
        if (start < n.length() && n.charAt(start) == '[') {
            end = n.indexOf(']', start) + 1; // an IPv6 literal keeps its colons
            return end > start ? n.substring(start, end) : null;
        }
        while (end < n.length() && n.charAt(end) != '/' && n.charAt(end) != ':' && n.charAt(end) != '?') end++;
        return end > start ? n.substring(start, end) : null;
    }

    /**
     * Who posted a card (§12.3): a channel, or the channel a forward came from. Only a broadcast channel is a poster;
     * a person, a bot or a group is not (§7.2).
     */
    public static final class Poster {
        /** The channel's name, shown when it has no username. */
        public final String title;
        /** Its active public usernames, the main one first; empty for a channel without one. */
        public final List<String> usernames;

        public Poster(String title, List<String> usernames) {
            this.title = title;
            List<String> u = new ArrayList<>();
            if (usernames != null) {
                for (String s : usernames) {
                    if (ProxyLink.validUsername(s) != null && !containsIgnoreCase(u, s)) u.add(s);
                }
            }
            this.usernames = Collections.unmodifiableList(u);
        }

        /** The main username, or null. */
        public String username() {
            return usernames.isEmpty() ? null : usernames.get(0);
        }

        /**
         * The username kept as the evidence of §12.3: the one the list names (declared), in its own spelling, when the
         * channel has it; else the main one. A channel may have several usernames and the list may name any of them.
         */
        public String evidenceFor(String declared) {
            if (declared != null) {
                for (String u : usernames) {
                    if (u.equalsIgnoreCase(declared)) return declared;
                }
            }
            return username();
        }

        /** The list names this channel: with this post, its curator is verified (§12.3). */
        public boolean confirms(String declared) {
            return declared != null && declared.equalsIgnoreCase(evidenceFor(declared));
        }

        private static boolean containsIgnoreCase(List<String> list, String s) {
            for (String x : list) {
                if (x.equalsIgnoreCase(s)) return true;
            }
            return false;
        }
    }
}
