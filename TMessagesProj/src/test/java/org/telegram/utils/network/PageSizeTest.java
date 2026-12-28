package org.telegram.utils.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PageSizeTest {
    private static final String A = "1 proxy.example:443", B = "0 proxy.example:443";

    private static PageSize chats() {
        return new PageSize(100, 10, 5);
    }

    /** Asks for a page and gets it. */
    private static int page(PageSize p) {
        final int n = p.of(100, A);
        p.arrived(n, A);
        return n;
    }

    @Test public void asMuchAsHasCome() {
        PageSize p = chats();
        final int[] sizes = {10, 10, 20, 40, 80, 100, 100};
        for (int n : sizes) assertEquals(n, page(p));
        p.lost();
        assertEquals("it was carried once: that a connection is lost now and then changes nothing", 100, page(p));
        assertEquals("a caller may want less", 7, p.of(7, A));
        assertEquals("but not more", 100, p.of(500, A));
    }

    /** The rule must never ask for what a new connection cannot carry: whatever that is, and wherever the last one was cut. */
    @Test public void nothingThatCannotCome() {
        for (int limit = 10; limit <= 300; limit++) {        // chats that one connection carries
            for (int before = 0; before <= limit; before += 5) { // it has carried other things before
                PageSize p = chats();
                int room = limit - before;
                for (int i = 0; i < 30; i++) {
                    final int n = p.of(100, A);
                    assertTrue(n + " asked for, " + limit + " fit", n <= limit);
                    if (n > room) {                          // cut in the middle: it comes over the next one
                        p.lost();
                        room = limit;
                    }
                    room -= n;
                    p.arrived(n, A);
                }
                assertEquals("and it does not stay small for nothing", true, p.of(100, A) * 4 >= Math.min(100, limit));
            }
        }
    }

    /** 4 KB: not even ten. */
    @Test public void aPageThatDoesNotCome() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(5, p.of(100, A));
        p.late(5, A);
        assertEquals("the smallest is not given up", 5, p.of(100, A));
        assertEquals(5, page(p));
        p.lost();
        assertEquals(5, page(p));
        assertEquals(5, page(p));
        assertEquals("the trouble is over", 10, page(p));
        assertEquals(20, page(p));
    }

    @Test public void aLargeOneThatDoesNotCome() {
        PageSize p = chats();
        for (int i = 0; i < 5; i++) page(p);
        assertEquals(100, p.of(100, A));
        p.late(100, A);
        assertEquals("from the start: ten had come", 10, page(p));
        assertEquals(10, page(p));
        assertEquals(20, page(p));
    }

    @Test public void late() {
        PageSize p = chats();
        assertTrue(p.isLate(20, 30_000, 8_192, 1));
        assertFalse("it may still come", p.isLate(20, 29_999, 90_000, 3));
        assertFalse("an outage: nothing arrives", p.isLate(20, 600_000, 8_191, 9));
        assertFalse("GPRS: the connection holds, and the page takes its time", p.isLate(100, 60_000, 300_000, 0));
        assertFalse("there is no smaller one", p.isLate(5, 600_000, 900_000, 9));
        assertTrue(p.canShrink(6));
        assertFalse(p.canShrink(5));
    }

    /** As the app has it: three at first, and the pinned ones beside them. A list that begins anew begins so again, whatever had come. */
    @Test public void aNewList() {
        PageSize p = new PageSize(100, 3, 1);
        final int[] sizes = {3, 3, 6, 12, 24, 48, 96, 100};
        for (int n : sizes) assertEquals(n, page(p));
        p.restart();
        for (int n : sizes) assertEquals(n, page(p));
        p.late(3, A);
        assertEquals(1, p.of(100, A));
        p.restart();
        assertEquals("what was too much for the last list may do for this one", 3, p.of(100, A));
    }

    /** Another network, or another proxy: nothing learned holds, and what was asked for before says nothing. */
    @Test public void anotherPath() {
        PageSize p = chats();
        for (int i = 0; i < 5; i++) page(p);
        assertEquals(10, p.of(100, B));
        p.arrived(100, A);
        assertEquals(10, p.of(100, B));
        p.late(10, A);
        assertEquals(10, p.of(100, B));
        p.late(10, B);
        assertEquals(5, p.of(100, B));
        assertEquals("back again: from the start", 10, p.of(100, A));
    }
}
