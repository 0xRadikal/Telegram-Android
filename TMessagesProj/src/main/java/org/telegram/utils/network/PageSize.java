package org.telegram.utils.network;

import java.util.Arrays;

/**
 * How many chats to ask for at once where a connection may carry only so much.
 * <p>
 * Some filters let every connection through at first, and then nothing more. In Iran, measured on 2026-12-28 from inside the country, some
 * forty packets of the client pass: that is 50 to 140 KB from the server. A page of 100 chats is some 50 KB. It comes, over the second
 * connection or the third, and a page of six takes as long: so the pages have to be large there, or the list takes minutes (REVIEW R253).
 * Elsewhere it is 16 KB: there a page of 100 never comes, however often it is sent again, and the server sends it first over every new
 * connection.
 * <p>
 * So Telegram's own 100 are asked for, and fewer only when a connection has ended in the middle of a page that is longer than all it had
 * carried. The first page of an empty list is small, that something is there soon: no more than a screen shows.
 * <p>
 * What was learned holds for the network and the proxy it was learned on, the path.
 */
public final class PageSize {
    /** A chat's bytes, packed: the first 100 of two real accounts had 55 KB, their heaviest 100 had 75, those far below 20 to 30; the heaviest chat had 8. */
    static final int LIGHT = 500, HEAVIEST = 4_000;
    /** A connection that had carried less than this when it was lost had been idle, or there is no network: that says nothing. */
    static final long NEXT_TO_NOTHING = 8 * 1024;
    /**
     * That it was in the middle of a page the MTProto engine tells only once 16 KB of the page are there. So where a connection had carried
     * less than this, it is a guess: the page is too long, by the least it may weigh; or else, after so many connections, by twice that.
     */
    static final long TOLD_FROM = 32 * 1024;
    /**
     * So many connections, and the page would have fitted into each: but not beside what comes with it every time. Where a connection carries
     * more than this, there is most likely room for both, and it only waits for its turn: there it takes four times as many.
     */
    static final int CROWDED = 3;
    static final long ROOM_FOR_BOTH = 48 * 1024;
    /** So many connections that nobody can say anything about, and a page is taken for too long, though it might have fitted (REVIEW R259, R271). */
    static final int UNTOLD = 4;
    /** The same where the client would know, and says that others went first: with tgnet's own connection they do, again and again, during a login behind Iran's filter. */
    static final int BELIEVED = 30;
    /**
     * So many pages in a row have to come before a larger one is asked for again, and twice as many each time that was too much (REVIEW R271).
     * Half of what does not fit fills most of a connection: there is little to gain, and what is lost by asking are some connections.
     */
    static final int CALM = 8, CALMEST = 64;

    /** A page that is waited for. */
    public static final class Page {
        public final int rows;
        final Object path;
        private int lost, cut, untold;

        Page(int rows, Object path) {
            this.rows = rows;
            this.path = path;
        }
    }

    private final int max, first;
    private Object path;
    private int weight = LIGHT;
    /** A page was too long for a connection. Until then there is no limit. */
    private boolean limited;
    /** What the last connections had carried that were lost. Some had little to carry: the best show what fits. */
    private final long[] carried = new long[8];
    private int next;
    private long since; // has come over the present one, in pages alone
    private int atMost; // for now, after a page that would have fitted alone
    private int came, calm = CALM; // since then
    private boolean grown;

    /** @param first so many when nothing is there yet */
    public PageSize(int max, int first) {
        this.max = max;
        this.first = first;
        atMost = max;
    }

    /**
     * The page to ask for on this path when so many are wanted.
     * @param empty nothing is there yet
     */
    public synchronized Page of(int wanted, boolean empty, Object path) {
        if (!path.equals(this.path)) {
            this.path = path;
            weight = LIGHT;
            limited = false;
            Arrays.fill(carried, 0);
            since = 0;
            atMost = max;
            came = 0;
            calm = CALM;
            grown = false;
        }
        return new Page(Math.max(1, Math.min(Math.min(wanted, empty ? first : atMost), fitting(weight))), path);
    }

    /** So many chats of this weight fit, and where there is little room the last page once more: the word that it is there may have been lost. */
    private int fitting(int weight) {
        long best = 0, second = 0;
        for (long bytes : carried) {
            if (bytes > best) {
                second = best;
                best = bytes;
            } else if (bytes > second) {
                second = bytes;
            }
        }
        // The engine sometimes connects anew without a word, and then two of them were counted as one: the best had carried half of that at least.
        final long most = Math.max(since, 20 * second >= 9 * best ? second : best);
        return limited ? (int) Math.max(1, Math.min(max, (most < ROOM_FOR_BOTH ? most / 2 : most * 2 / 3) / weight)) : max;
    }

    /** It has come. */
    public synchronized void arrived(Page page) {
        if (page.path.equals(path)) {
            since += (long) page.rows * weight;
            if (atMost < max && ++came >= calm) {
                came = 0;
                grown = true;
                atMost = Math.min(max, 2 * atMost);
            }
        }
    }

    /**
     * The connection was lost while pages were waited for. For each of them {@link #lost(Page, long, long)} follows.
     * @param bytes what it had carried
     */
    public synchronized void lost(long bytes) {
        since = 0;
        carried[next++ % carried.length] = bytes;
    }

    /**
     * @param bytes what the connection had carried
     * @param cut   the size of the page, if the connection has ended in the middle of it, and the client knows; else 0
     * @param knows the client would know, whatever else was in the packet: tgnet's own connection does, the MTProto engine does not
     * @return whether this page should be asked for again, smaller
     */
    public synchronized boolean lost(Page page, long bytes, long cut, boolean knows) {
        if (!page.path.equals(path) || bytes < NEXT_TO_NOTHING) {
            return false;
        }
        page.lost++;
        if (cut > 0) {
            weight = (int) Math.max(LIGHT, Math.min(HEAVIEST, cut / page.rows));
            if (cut <= bytes && ++page.cut < (bytes >= ROOM_FOR_BOTH ? 4 * CROWDED : CROWDED)) {
                return false;
            }
            if (cut <= bytes) {
                half(page);
            }
            return tooLong(page);
        }
        final long needs = (long) page.rows * weight;
        if (bytes >= TOLD_FROM) {
            // Others went first, or the server sends the page before all else over every connection, in one packet with whatever it has kept, and
            // the engine cannot say what was on its way (REVIEW R259: a page of 100 was asked for again and again, and 63 chats were all there
            // ever were). Then it is too long if no connection has carried as much as it weighs at least, or if some did not bring it: of 100 real
            // chats many weigh more than a connection carries, and it was a dozen for each of them.
            // Who knows is believed that others went first, but not for ever: a server might pack the page together with them.
            final boolean never = needs > best();
            if (++page.untold < (knows ? BELIEVED : never ? 2 : UNTOLD)) {
                return false;
            }
            if (!never) {
                half(page);
            }
            return tooLong(page);
        }
        if (needs > 2 * bytes || needs > bytes && page.lost >= 2) {
            return tooLong(page);
        }
        if (page.lost >= CROWDED && 2 * weight <= HEAVIEST) {
            weight *= 2;
            return tooLong(page);
        }
        return false;
    }

    private long best() {
        long best = 0;
        for (long bytes : carried) best = Math.max(best, bytes);
        return best;
    }

    private void half(Page page) {
        if (grown) {
            calm = Math.min(CALMEST, 2 * calm);
        }
        grown = false;
        came = 0;
        atMost = Math.max(1, page.rows / 2);
    }

    private boolean tooLong(Page page) {
        limited = true;
        return Math.min(atMost, fitting(weight)) < page.rows;
    }
}
