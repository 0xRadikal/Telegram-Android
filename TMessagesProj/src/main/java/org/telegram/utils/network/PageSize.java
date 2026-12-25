package org.telegram.utils.network;

/**
 * How much to ask for at once where a connection may carry only so much.
 * <p>
 * Some filters let every connection through for its first few kilobytes, and then nothing more. Small answers arrive, so everything
 * looks connected; a page of 100 chats is some 50 KB, and never does, however often it is sent again: the list stays empty but for the
 * pinned chats. So one that does not come is asked for again, smaller, and the next ones are no larger. What was learned holds for the
 * network and the proxy it was learned on, the path. Where pages come, nothing changes. (A small first page and larger ones after it
 * was tried: on EDGE the first chats were there 3 s sooner, and on GPRS all 400 of them 50 s later.)
 */
public final class PageSize {
    /** A page may be late after so long. */
    public static final long PATIENCE_MS = 15_000;
    /** So much of it, or of anything, has arrived meanwhile: in an outage nothing does. */
    public static final long SOME_BYTES = 8 * 1024;

    private final int[] smaller;
    private Object path;
    private int limit; // no more than this

    /** @param smaller the sizes to try, one after the other, where a page does not come */
    public PageSize(int... smaller) {
        this.smaller = smaller.clone();
    }

    /** How many to ask for on this path when so many are wanted. */
    public synchronized int of(int wanted, Object path) {
        if (!path.equals(this.path)) {
            this.path = path;
            limit = Integer.MAX_VALUE;
        }
        return Math.min(wanted, limit);
    }

    /** The next smaller size to try; 0: there is none. */
    private int below(int asked) {
        for (int s : smaller) if (s < asked) return s;
        return 0;
    }

    public boolean canShrink(int asked) {
        return below(asked) > 0;
    }

    /**
     * Whether a smaller page should be asked for instead. Where connections are cut, parts of the page arrive again and again, and the
     * connection is lost each time. On a slow link it is not, however long the page takes.
     * @param received bytes, of anything, since the page was asked for
     * @param lost     how often the connection was lost since then
     */
    public boolean isLate(int asked, long waitedMs, long received, int lost) {
        return canShrink(asked) && waitedMs >= PATIENCE_MS && lost > 0 && received >= SOME_BYTES;
    }

    /** A page of this size did not come. */
    public synchronized void late(int asked, Object path) {
        if (path.equals(this.path) && canShrink(asked)) limit = Math.min(limit, below(asked));
    }
}
