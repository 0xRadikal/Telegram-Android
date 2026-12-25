package org.telegram.utils.network;

/**
 * How much to ask for at once where a connection may carry only so much.
 * <p>
 * Some filters let every connection through for its first few kilobytes, and then nothing more. Small answers arrive, so everything
 * looks connected; a page of 100 chats is some 50 KB, and never does, however often it is sent again: the list stays empty but for the
 * pinned chats. So the first page is a screenful, which is there sooner on any network, the next ones are full ones, and one that does
 * not come is asked for again, smaller. What was learned holds for the network and the proxy it was learned on, the path.
 */
public final class PageSize {
    /** A page may be late after so long. */
    public static final long PATIENCE_MS = 15_000;

    private final int max, first, min, weight;
    private Object path;
    private int size; // to ask for now
    private int cap;  // no more than this
    private int came; // the largest that has come

    /** @param weight of one of what a page holds many of, in bytes, about */
    public PageSize(int max, int first, int min, int weight) {
        if (min < 1 || first < min || max < first) throw new IllegalArgumentException(max + ", " + first + ", " + min);
        this.max = max;
        this.first = first;
        this.min = min;
        this.weight = weight;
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

    /**
     * Whether a smaller page should be asked for instead. Where connections are cut, parts of the page arrive again and again, and the
     * connection is lost each time. On a slow link it is not, however long the page takes; in an outage nothing arrives.
     * @param received bytes, of anything, since the page was asked for
     * @param lost     how often the connection was lost since then
     */
    public boolean isLate(int asked, long waitedMs, long received, int lost) {
        return canShrink(asked) && waitedMs >= PATIENCE_MS && lost > 0 && received >= (long) asked * weight;
    }

    /** A page of this size did not come: back to one that did, or to half of it. */
    public synchronized void late(int asked, Object path) {
        if (!path.equals(this.path)) return;
        cap = Math.max(min, Math.min(cap, came > 0 && came < asked ? came : asked / 2));
        size = Math.min(size, cap);
    }

    /** A page of this size has come. The next one after a screenful is what is missing from a full one, and then full ones follow. */
    public synchronized void arrived(int asked, Object path) {
        if (!path.equals(this.path)) return;
        came = Math.max(came, asked);
        if (asked >= size) size = Math.min(cap, size < max - size ? max - size : max);
    }
}
