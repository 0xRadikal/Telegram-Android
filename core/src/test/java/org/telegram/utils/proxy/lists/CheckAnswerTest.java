package org.telegram.utils.proxy.lists;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CheckAnswerTest {

    @Test
    public void everyQuestionAnswered() {
        for (long ping : new long[]{1, 230, 9_999}) {
            for (long further : new long[]{0, 1, 1_850, 60_000}) {
                for (int answered : new int[]{1, 5, 63, 64, 90}) {
                    final long a = CheckAnswer.passed(answered, ping, further);
                    assertTrue(a > 0 && CheckAnswer.passed(a));
                    assertEquals(ping, CheckAnswer.ping(a));
                    assertEquals(further, CheckAnswer.furtherMs(a));
                    assertEquals(answered, CheckAnswer.answered(a));
                    assertFalse(CheckAnswer.breaks(a));
                    assertEquals("fewer than all: on a slow link there was no time for more", answered >= 64, CheckAnswer.lasts(a));
                }
            }
        }
    }

    @Test
    public void aPlainPingIsOne() { // a WEB proxy's check asks one question: its answer is the ping, as it always was
        assertEquals(230, CheckAnswer.ping(230));
        assertEquals(0, CheckAnswer.furtherMs(230));
        assertEquals(0, CheckAnswer.ping(0));
        assertFalse(CheckAnswer.breaks(230));
        assertFalse("nobody has asked for that", CheckAnswer.lasts(230));
    }

    @Test
    public void noAnswer() {
        assertEquals(-1, CheckAnswer.ping(-1));
        assertEquals(0, CheckAnswer.answered(-1));
        assertEquals(0, CheckAnswer.furtherMs(-1));
        assertFalse(CheckAnswer.breaks(-1));
        assertFalse(CheckAnswer.passed(-1) || CheckAnswer.lasts(-1));
        assertEquals(-1, CheckAnswer.brokeOff(0, 300, 2_000));
    }

    @Test
    public void brokeOff() {
        for (int answered : new int[]{1, 4, 5, 18, 47, 255}) {
            for (long ping : new long[]{1, 230, 9_999}) {
                for (long further : new long[]{0, 2_540, 60_000}) {
                    final long a = CheckAnswer.brokeOff(answered, ping, further);
                    assertTrue(a < -1);
                    assertEquals(answered, CheckAnswer.answered(a));
                    assertEquals(ping, CheckAnswer.ping(a));
                    assertEquals(further, CheckAnswer.furtherMs(a));
                    assertEquals(answered >= CheckAnswer.QUESTIONS, CheckAnswer.breaks(a));
                    assertFalse(CheckAnswer.passed(a) || CheckAnswer.lasts(a));
                }
            }
        }
        assertEquals(255, CheckAnswer.answered(CheckAnswer.brokeOff(1_000, 230, 0)));
    }

    /** The same numbers as in jni/tgnet/ProxyCheckInfo.h: ping + (answered << 24) + (further << 32), and -1 - that. */
    @Test
    public void asTheNativeClientSaysIt() {
        assertEquals(300 + (64L << 24) + (1_710L << 32), CheckAnswer.passed(64, 300, 1_710));
        assertEquals(-1 - (300 + (18L << 24) + (2_540L << 32)), CheckAnswer.brokeOff(18, 300, 2_540));
        assertEquals("a ping of hours is none", (1 << 24) - 1, CheckAnswer.ping(CheckAnswer.passed(5, 1L << 30, 0)));
    }

    @Test
    public void theLongCheckAsksMoreThanAnyCutConnectionCarried() {
        assertTrue(CheckAnswer.QUESTIONS > 3 && CheckAnswer.QUESTIONS < 16); // dead after 1 to 3; cut after 16 to 21
        assertTrue(CheckAnswer.HOLD_QUESTIONS >= 45 * 4 / 3 && CheckAnswer.HOLD_QUESTIONS <= 0xff);
    }
}
