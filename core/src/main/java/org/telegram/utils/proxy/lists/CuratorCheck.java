package org.telegram.utils.proxy.lists;

/**
 * M5, SPEC §7.2: when the curator of a list is checked, and what the list shows. The verdict itself is
 * {@link CuratorBinding#reason}'s; a check asks Telegram for the channel the list names (its description and pinned
 * post), so it needs a logged-in account. Before login, and until a check verifies the channel the list names now for
 * the URL it has now, the list shows the channel as a plain claim ("via @channel", §7.4).
 */
public final class CuratorCheck {
    private CuratorCheck() {}

    /** A verdict is looked at again at most once a day (§7.2). */
    public static final long RECHECK_MS = 24L * 60 * 60 * 1000;
    /** A check that could not finish (no network, a flood wait) is tried again after this long. */
    public static final long RETRY_MS = 60L * 60 * 1000;

    public enum Shown { NONE, CLAIMED, VERIFIED }

    /** NONE: the list names no channel. VERIFIED: the last check verified this channel for this URL. Else CLAIMED. */
    public static Shown shown(ListsState.ListInfo l) {
        if (l == null || l.providerChannel == null) return Shown.NONE;
        if (l.curatorVerified && l.providerChannel.equalsIgnoreCase(l.curatorChannel) && l.sourceValue != null
                && l.sourceValue.equals(l.curatorUrl)) {
            return Shown.VERIFIED;
        }
        return Shown.CLAIMED;
    }

    /**
     * Whether the curator of a list with a link should be checked now: it names a channel, and the last check was
     * about another channel or URL, or there was none, or it is a day old (an hour after one that could not finish).
     */
    public static boolean isDue(ListsState.ListInfo l, long now) {
        if (l == null || l.providerChannel == null || !"url".equals(l.sourceType) || l.sourceValue == null) return false;
        if (!l.providerChannel.equalsIgnoreCase(l.curatorChannel) || !l.sourceValue.equals(l.curatorUrl)
                || l.curatorCheckedAt <= 0) {
            return true;
        }
        final long age = now - l.curatorCheckedAt;
        return age < 0 || age >= (l.curatorCheckFailed ? RETRY_MS : RECHECK_MS); // a clock set back: check again
    }

    /** A finished check: verifiedBy is CuratorBinding.reason's answer, null when not verified. */
    public static void applyResult(ListsState.ListInfo l, String channel, String url, String verifiedBy, long now) {
        l.curatorChannel = channel;
        l.curatorUrl = url;
        l.curatorVerified = verifiedBy != null;
        l.curatorVerifiedBy = verifiedBy;
        l.curatorCheckedAt = now;
        l.curatorCheckFailed = false;
        if (verifiedBy != null) {
            l.verifiedAt = now;
        }
    }

    /**
     * SPEC §12.3: the user tapped a Proxy List card for this list that a channel posted (or a forward of one), with
     * this username (see {@link ProxyListCard.Poster#evidenceFor}). The evidence is kept, and when it is new the list
     * is checked again at once: its verdict may become "verified by post". Evidence from the channel the list names
     * stays; another channel's card does not replace it.
     *
     * @return true if the evidence changed (the list must be saved and checked)
     */
    public static boolean notePostedBy(ListsState.ListInfo l, String username) {
        if (l == null || username == null || username.equalsIgnoreCase(l.curatorPostedBy)) return false;
        if (l.providerChannel != null && l.providerChannel.equalsIgnoreCase(l.curatorPostedBy)) return false;
        l.curatorPostedBy = username;
        l.curatorCheckedAt = 0; // due now (isDue)
        return true;
    }

    /**
     * A check that could not finish. A verdict for the same channel and URL stays: a network problem revokes nothing.
     * For another channel or URL there is no verdict yet.
     */
    public static void applyFailure(ListsState.ListInfo l, String channel, String url, long now) {
        if (channel == null || !channel.equalsIgnoreCase(l.curatorChannel) || url == null || !url.equals(l.curatorUrl)) {
            l.curatorChannel = channel;
            l.curatorUrl = url;
            l.curatorVerified = false;
            l.curatorVerifiedBy = null;
        }
        l.curatorCheckedAt = now;
        l.curatorCheckFailed = true;
    }
}
