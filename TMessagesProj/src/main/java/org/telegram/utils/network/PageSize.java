package org.telegram.utils.network;

/**
 * How much to ask for at once where a connection may carry only so much.
 * <p>
 * Some filters let every connection through for its first few kilobytes, and then nothing more. Small answers arrive, so everything
 * looks connected; a page of 100 chats is some 50 KB, and never does, however often it is sent again. It must not even be asked for:
 * the server sends it first over every new connection, and tgnet's engine tells it only once that nobody wants the answer any more,
 * over a connection that is dead by then. (Emulator runs 51753643765 and 51715287273: in 320 s no chat at all, and all 400 in 102 s.)
 * <p>
 * So a page is no larger than what has come through since a connection was last lost: 3, 3, 6, 12, 24, 48, 96, 100. Whoever carried that
 * carries the next page as well, at the latest over a new connection. It begins with three: the pinned chats are asked for beside the first
 * page, all at once, and both have to fit into one connection, or the server sends both again, for ever. Chats with long posts and link
 * previews weigh two or three times as much as others: five and ten of those never came where a connection carries 16 KB (emulator runs
 * 52230634311 and 52233222576). (tools/rotation-sim/chats tries every limit from 6 to 80 KB, with light and heavy ones.)
 * <p>
 * What was learned holds for the network and the proxy it was learned on, the path. A page that does not come all the same is asked for
 * again, smaller.
 */
public final class PageSize {
    /**
     * A page may be late after so long. One that fits may still take 20 s: the last connection falls silent in the middle of it, tgnet
     * gives that up after 5 to 17 s, and it comes over the next.
     */
    public static final long PATIENCE_MS = 30_000;
    /** So much of it, or of anything, has arrived meanwhile: in an outage nothing does. */
    public static final long SOME_BYTES = 8 * 1024;

    private final int max, first, min;
    private Object path;
    private int start;   // so many at least
    private int carried; // came since the connection was last lost
    private int proven;  // the most that ever did

    public PageSize(int max, int first, int min) {
        this.max = max;
        this.first = first;
        this.min = min;
    }

    /** How many to ask for on this path when so many are wanted. */
    public synchronized int of(int wanted, Object path) {
        if (!path.equals(this.path)) {
            this.path = path;
            start = first;
            carried = proven = 0;
        }
        return Math.min(wanted, Math.min(max, Math.max(start, proven)));
    }

    /** So many have come. */
    public synchronized void arrived(int rows, Object path) {
        if (path.equals(this.path)) {
            carried += rows;
            proven = Math.max(proven, carried);
        }
    }

    /** The connection was lost. */
    public synchronized void lost() {
        carried = 0;
    }

    /** The list begins anew, and the pinned chats are asked for beside its first page again: a small one. */
    public synchronized void restart() {
        start = first;
        carried = proven = 0;
    }

    public boolean canShrink(int asked) {
        return asked > min;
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

    /** A page of this size did not come: from the start, or from half of it. */
    public synchronized void late(int asked, Object path) {
        if (path.equals(this.path)) {
            if (asked <= start) start = Math.max(min, asked / 2);
            carried = proven = 0;
        }
    }
}
