package org.telegram.utils.network;

/**
 * How much to ask for at once where a connection may carry only so much.
 * <p>
 * Some filters let every connection through for its first ten packets or so, and then nothing more. Small answers arrive, so everything
 * looks connected; a page of 100 chats is some 50 KB, and never does, however often it is sent again: the list stays empty but for the
 * pinned chats. So the first page is a screenful, the next ones grow while they come quickly, and one that does not come is asked for
 * again, smaller. What was learned holds for the network and the proxy it was learned on, the path.
 */
public final class PageSize {
    /** A page that has not come for so long, while there was a connection, is late. */
    public static final long PATIENCE_MS = 15_000;
    /** One that came within this time leaves room for more. */
    public static final long QUICK_MS = 5_000;

    private final int max, first, min;
    private Object path;
    private int size; // to ask for now
    private int cap;  // no more than this
    private int came; // the largest that has come

    public PageSize(int max, int first, int min) {
        if (min < 1 || first < min || max < first) throw new IllegalArgumentException(max + ", " + first + ", " + min);
        this.max = max;
        this.first = first;
        this.min = min;
    }

    /** How many to ask for on this path when so many are wanted. */
    public synchronized int of(int wanted, Object path) {
        if (!path.equals(this.path)) {
            this.path = path;
            size = first;
            cap = max;
            came = 0;
        }
        return Math.min(wanted, size);
    }

    /** Whether there is a smaller page to try when one of this size is late. */
    public boolean canShrink(int asked) {
        return asked > min;
    }

    /** A page of this size did not come: back to one that did, or to half of it. */
    public synchronized void late(int asked, Object path) {
        if (!path.equals(this.path)) return;
        cap = Math.max(min, Math.min(cap, came > 0 && came < asked ? came : asked / 2));
        size = Math.min(size, cap);
    }

    /** A page of this size has come, after so long. */
    public synchronized void arrived(int asked, long tookMs, Object path) {
        if (!path.equals(this.path)) return;
        came = Math.max(came, asked);
        if (asked >= size && tookMs <= QUICK_MS) size = Math.min(cap, size * 2);
    }
}
