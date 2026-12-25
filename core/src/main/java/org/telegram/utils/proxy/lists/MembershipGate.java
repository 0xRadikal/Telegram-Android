package org.telegram.utils.proxy.lists;

/**
 * SPEC §12.4/§12.5 (+ §5.7): gating is real only where Telegram or the curator's server enforces it.
 * Losing membership pauses a list; it never drops the working connection (paused proxies stay last-resort
 * failover candidates, see {@link FailoverPlanner}); unknown membership fails open.
 */
public final class MembershipGate {
    private MembershipGate() {}

    public enum Gate {
        /** URL list or public channel: nothing to enforce ("Also join" is only an option). */
        OPEN,
        /** Posts of a private channel: Telegram answers CHANNEL_PRIVATE to non-members. */
        MEMBERS,
        /** Private channel joined through a Star-subscription invite. */
        PAID,
        /** Personal URL issued by the curator's bot; the curator's server revokes it. */
        PERSONAL
    }

    public enum Membership { MEMBER, LEFT, UNKNOWN }

    public static boolean isPaused(Gate gate, Membership membership) {
        if (gate == Gate.OPEN) return false;
        return membership == Membership.LEFT;                      // UNKNOWN (e.g. offline) fails open
    }

    /** For PERSONAL lists: the curator revoked the URL (the member left). Pauses instead of "server error". */
    public static boolean isAccessEnded(Gate gate, int httpStatus) {
        return gate == Gate.PERSONAL && (httpStatus == 401 || httpStatus == 403 || httpStatus == 410);
    }

    /**
     * SPEC §5.7: may a shared proxy carry a reference to its list?
     * Only open lists with a public URL or a public channel. Never private channels (invite would leak) and never
     * personal URLs (the token would let anyone use the member's access and get the member revoked).
     */
    public static boolean mayShareListReference(Gate gate, boolean personal) {
        return gate == Gate.OPEN && !personal;
    }
}
