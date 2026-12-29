package org.telegram.utils.proxy.lists;

import java.util.Locale;

/**
 * SPEC §7.2 two-way binding. The list names a channel (profile-channel), AND that channel confirms the list:
 * by its description, by its pinned post, or by having posted the Proxy List card (§12.3).
 * Description rule: a token "host/segment[/segment…]" (scheme optional) that is a prefix of the scheme-less list
 * URL ending at a path-segment boundary — so "raw.githubusercontent.com/0x" does NOT confirm ".../0xRadikal/…".
 */
public final class CuratorBinding {
    private CuratorBinding() {}

    /**
     * @param declaredChannel  the list's profile-channel (or JSON channel), may be null
     * @param channel          the channel being checked (username), never null
     * @param postedByChannel  username of the channel that posted (or originally posted, if forwarded) the card, or null
     * @param about            the channel's description, or null
     * @param pinnedText       text (and URLs) of the channel's pinned post, or null
     * @param listUrl          the list's https URL
     */
    public static boolean verified(String declaredChannel, String channel, String postedByChannel,
                                   String about, String pinnedText, String listUrl) {
        return reason(declaredChannel, channel, postedByChannel, about, pinnedText, listUrl) != null;
    }

    /**
     * The same verdict, with how the channel confirmed the list: {@link #BY_POST}, {@link #BY_ABOUT} or
     * {@link #BY_PINNED} (in that order); null when the curator is not verified.
     */
    public static String reason(String declaredChannel, String channel, String postedByChannel,
                                String about, String pinnedText, String listUrl) {
        if (declaredChannel == null || channel == null || !declaredChannel.equalsIgnoreCase(channel)) return null;
        if (postedByChannel != null && postedByChannel.equalsIgnoreCase(channel)) return BY_POST;
        if (aboutConfirms(about, listUrl)) return BY_ABOUT;
        if (pinnedConfirms(pinnedText, listUrl)) return BY_PINNED;
        return null;
    }

    public static final String BY_POST = "post", BY_ABOUT = "about", BY_PINNED = "pinned";

    public static boolean aboutConfirms(String about, String listUrl) {
        if (about == null || listUrl == null) return false;
        String target = schemeless(ProxyListLink.normalizeUrl(listUrl));
        if (target == null) return false;
        for (String raw : about.split("\\s+")) {
            String token = stripPunctuation(raw);
            if (token.regionMatches(true, 0, "https://", 0, 8)) token = token.substring(8);
            else if (token.regionMatches(true, 0, "http://", 0, 7)) token = token.substring(7);
            int slash = token.indexOf('/');
            if (slash <= 0 || slash == token.length() - 1) continue;          // needs host + at least one segment
            String host = token.substring(0, slash).toLowerCase(Locale.ROOT);
            String path = token.substring(slash);
            String candidate = host + path;
            if (!target.startsWith(candidate)) continue;
            if (target.length() == candidate.length() || candidate.endsWith("/")) return true;
            char next = target.charAt(candidate.length());
            if (next == '/' || next == '?') return true;                       // segment boundary
        }
        return false;
    }

    public static boolean pinnedConfirms(String pinnedText, String listUrl) {
        if (pinnedText == null || listUrl == null) return false;
        String target = ProxyListLink.normalizeUrl(listUrl);
        if (target == null) return false;
        for (String raw : pinnedText.split("\\s+")) {
            String token = stripPunctuation(raw);
            ProxyListLink link = ProxyListLink.parse(token);
            if (link != null && link.source == ProxyListLink.Source.URL && target.equals(link.identity())) return true;
            if (token.regionMatches(true, 0, "https://", 0, 8) && target.equals(ProxyListLink.normalizeUrl(token))) return true;
        }
        return false;
    }

    private static String schemeless(String normalized) {
        if (normalized == null) return null;
        int i = normalized.indexOf("://");
        return i < 0 ? null : normalized.substring(i + 3);
    }

    private static String stripPunctuation(String t) {
        int end = t.length();
        while (end > 0 && ".,;:!)]}>»\"'".indexOf(t.charAt(end - 1)) >= 0) end--;
        int start = 0;
        while (start < end && "([{<«\"'".indexOf(t.charAt(start)) >= 0) start++;
        return t.substring(start, end);
    }
}
