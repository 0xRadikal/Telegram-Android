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

    @Test public void aScreenfulFirstThenMore() {
        PageSize p = chats();
        int[] sizes = {20, 40, 80, 100, 100};
        for (int size : sizes) {
            assertEquals(size, p.of(100, A));
            p.arrived(size, 300, A);
        }
        assertEquals("a caller may want less", 10, p.of(10, A));
    }

    /** A connection carries 16 KB; 20 chats are 10, 40 are 19. */
    @Test public void backToWhatCame() {
        PageSize p = chats();
        p.arrived(p.of(100, A), 400, A);
        assertEquals(40, p.of(100, A));
        p.late(40, A);
        for (int i = 0; i < 9; i++) {
            assertEquals("not 40 again: that costs 15 s each time", 20, p.of(100, A));
            p.arrived(20, 400, A);
        }
    }

    /** 40 KB: 40 came, 80 did not. */
    @Test public void theLargestThatCame() {
        PageSize p = chats();
        p.arrived(p.of(100, A), 400, A);
        p.arrived(p.of(100, A), 400, A);
        p.late(p.of(100, A), A);
        assertEquals(40, p.of(100, A));
        p.arrived(10, 100, A); // the archive's last chats
        assertEquals("a small page says nothing about a larger one", 40, p.of(100, A));
    }

    /** 8 KB: not even the first page. */
    @Test public void halfOfWhatDidNotComeWhereNothingHas() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(10, p.of(100, A));
        p.arrived(10, 200, A);
        assertEquals("20 did not come", 10, p.of(100, A));
        p.late(10, A);
        assertEquals("10 had come before, now it does not", 5, p.of(100, A));
    }

    @Test public void slowOnesDoNotGrow() {
        PageSize p = chats();
        p.arrived(p.of(100, A), PageSize.QUICK_MS + 1, A);
        assertEquals(20, p.of(100, A));
        p.arrived(20, PageSize.QUICK_MS, A);
        assertEquals(40, p.of(100, A));
    }

    @Test public void theSmallestIsNotGivenUp() {
        PageSize p = chats();
        assertTrue(p.canShrink(100));
        assertTrue(p.canShrink(6));
        assertFalse(p.canShrink(5));
        for (int i = 0; i < 6; i++) p.late(p.of(100, A), A);
        assertEquals(5, p.of(100, A));
        p.arrived(5, 100, A);
        assertEquals("nothing above it has come", 5, p.of(100, A));
    }

    @Test public void lateOnlyIfSomethingArrives() {
        PageSize p = chats();
        assertTrue(p.isLate(20, 15_000, 10_000));
        assertFalse("it may still come", p.isLate(20, 14_999, 90_000));
        assertFalse("an outage, or a link that is slower than anything", p.isLate(20, 600_000, 9_999));
        assertFalse(p.isLate(40, 15_000, 19_999));
        assertTrue(p.isLate(40, 15_000, 20_000));
        assertFalse("there is no smaller one", p.isLate(5, 600_000, 900_000));
    }

    /** Another network, or another proxy: nothing learned holds, and an answer that was asked for before says nothing. */
    @Test public void anotherPath() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(20, p.of(100, B));
        p.late(20, A);
        p.arrived(20, 100, A);
        assertEquals(20, p.of(100, B));
        p.arrived(20, 100, B);
        assertEquals(40, p.of(100, B));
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

    /**
     * What it is for, in numbers: the chats of an account (1,000, some 480 bytes each) over connections that carry so many bytes and then
     * freeze. The engine notices that after 6 s, and a page that is cut has to come whole over the next connection.
     */
    @Test public void aThousandChatsOverConnectionsThatFreeze() {
        for (int limit : new int[] {8_000, 14_000, 25_000, 40_000}) {
            PageSize p = chats();
            double t = 0, first = -1;
            int got = 0, left = limit;
            while (got < 400 && t < 3_600) {
                int n = p.of(100, A), bytes = 480 * n;
                if (bytes > left) { // this connection freezes, and another one is made
                    t += 6;
                    left = limit;
                }
                if (bytes > limit) {
                    t += PageSize.PATIENCE_MS / 1000. - 6;
                    p.late(n, A);
                    continue;
                }
                left -= bytes;
                t += 0.3;
                p.arrived(n, 300, A);
                got += n;
                if (first < 0) first = t;
            }
            assertTrue(limit + " bytes: " + got + " chats", got >= 400);
            assertTrue(limit + " bytes: the first after " + first, first <= 22);
            assertTrue(limit + " bytes: " + t, t <= 300);
        }
    }
}
