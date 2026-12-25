package org.telegram.utils.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

public class PageSizeTest {
    private static final String A = "1 proxy.example:443", B = "0 proxy.example:443";

    private static PageSize chats() {
        return new PageSize(100, 20, 5, 500);
    }

    /** The app loads 400 chats by itself: these are 400, in one page more than before. */
    @Test public void aScreenfulFirstThenFullPages() {
        PageSize p = chats();
        int sum = 0;
        for (int size : new int[] {20, 80, 100, 100, 100}) {
            assertEquals(size, p.of(100, A));
            p.arrived(size, A);
            sum += size;
        }
        assertEquals(400, sum);
        assertEquals("a caller may want less", 10, p.of(10, A));
    }

    /** A connection carries 16 KB; 20 chats are 10, 80 are 38. */
    @Test public void backToWhatCame() {
        PageSize p = chats();
        p.arrived(p.of(100, A), A);
        assertEquals(80, p.of(100, A));
        p.late(80, A);
        for (int i = 0; i < 9; i++) {
            assertEquals("not 80 again: that costs 15 s each time", 20, p.of(100, A));
            p.arrived(20, A);
        }
    }

    /** 45 KB: 80 came, 100 did not. */
    @Test public void theLargestThatCame() {
        PageSize p = chats();
        p.arrived(p.of(100, A), A);
        p.arrived(p.of(100, A), A);
        p.late(p.of(100, A), A);
        assertEquals("not half of what did not come", 80, p.of(100, A));
        p.arrived(80, A);
        assertEquals(80, p.of(100, A));
    }

    /** 8 KB: not even the first page. */
    @Test public void halfOfWhatDidNotComeWhereNothingHas() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(10, p.of(100, A));
        p.arrived(10, A);
        assertEquals("20 did not come", 10, p.of(100, A));
        p.late(10, A);
        assertEquals("10 had come before, now it does not", 5, p.of(100, A));
    }

    @Test public void aSmallPageSaysNothingAboutALargerOne() {
        PageSize p = chats();
        assertEquals(20, p.of(100, A));
        p.arrived(10, A); // the archive's last chats
        assertEquals(20, p.of(100, A));
    }

    @Test public void theSmallestIsNotGivenUp() {
        PageSize p = chats();
        assertTrue(p.canShrink(100));
        assertTrue(p.canShrink(6));
        assertFalse(p.canShrink(5));
        for (int i = 0; i < 6; i++) p.late(p.of(100, A), A);
        assertEquals(5, p.of(100, A));
        p.arrived(5, A);
        assertEquals("nothing above it has come", 5, p.of(100, A));
    }

    @Test public void late() {
        PageSize p = chats();
        assertTrue(p.isLate(20, 15_000, 10_000, 1));
        assertFalse("it may still come", p.isLate(20, 14_999, 90_000, 3));
        assertFalse("an outage: nothing arrives", p.isLate(20, 600_000, 9_999, 9));
        assertFalse("GPRS: the connection holds, and the page takes its time", p.isLate(100, 60_000, 300_000, 0));
        assertFalse(p.isLate(80, 15_000, 39_999, 1));
        assertTrue(p.isLate(80, 15_000, 40_000, 1));
        assertFalse("there is no smaller one", p.isLate(5, 600_000, 900_000, 9));
    }

    /** Another network, or another proxy: nothing learned holds, and an answer that was asked for before says nothing. */
    @Test public void anotherPath() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(20, p.of(100, B));
        p.late(20, A);
        p.arrived(20, A);
        assertEquals(20, p.of(100, B));
        p.arrived(20, B);
        assertEquals(80, p.of(100, B));
        assertEquals("back again: from the start", 20, p.of(100, A));
    }

    @Test public void sizesThatMakeNoSense() {
        for (int[] s : new int[][] {{5, 10, 1}, {10, 5, 6}, {10, 5, 0}, {0, 0, 0}}) {
            try {
                new PageSize(s[0], s[1], s[2], 500);
                fail(s[0] + ", " + s[1] + ", " + s[2]);
            } catch (IllegalArgumentException expected) {
                // as it should be
            }
        }
    }
}
