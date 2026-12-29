package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class NameSanitizerTest {

    @Test public void removesControlsAndBidiOverrides() {
        assertEquals("abc", NameSanitizer.sanitize("a‮b\nc\u0007", 64));
        assertEquals("xy", NameSanitizer.sanitize("x⁦y⁩", 64));
    }

    @Test public void keepsZwnjAndZwj() {
        String persian = "می‌خواهم";       // می‌خواهم with ZWNJ
        assertEquals(persian, NameSanitizer.sanitize(persian, 64));
        String family = "👨‍👩‍👧";          // ZWJ sequence
        assertEquals(family, NameSanitizer.sanitize(family, 64));
    }

    @Test public void trimsAndEmptyBecomesNull() {
        assertEquals("a b", NameSanitizer.sanitize("  a b  ", 64));
        assertNull(NameSanitizer.sanitize(" ‮\n ", 64));
        assertNull(NameSanitizer.sanitize(null, 64));
    }

    @Test public void lineSeparatorsAndHalvesOfCharactersGo() { // REVIEW R220
        assertEquals("FastTap here", NameSanitizer.sanitize("Fast\u2028Tap\u2029 here", 64));
        assertEquals("Nice", NameSanitizer.sanitize("Nice \ud83d", 64));
        assertEquals("ab", NameSanitizer.sanitize("a\udc00b", 64));
        assertEquals("\ud83d\ude80 ok", NameSanitizer.sanitize("\ud83d\ude80 ok", 64)); // a whole one stays
    }

    @Test public void aNameThatShowsNothingIsNone() { // REVIEW R220
        for (String s : new String[] {"\u200c", "\u200b\u200e", "\ufeff \u2060", "\u00ad", "\u061c", "\u3164", "\uffa0", "\u115f\u1160", "\u2800", "\u034f", "\ufe0f"}) {
            assertNull("U+" + Integer.toHexString(s.codePointAt(0)), NameSanitizer.sanitize(s, 64));
        }
        StringBuilder far = new StringBuilder();
        for (int i = 0; i < 64; i++) far.append('\u3164');
        assertNull("what is visible is cut off", NameSanitizer.sanitize(far + "x", 64));
        assertEquals("\u3164x", NameSanitizer.sanitize("\u3164x", 64));
        assertEquals("\u2764\ufe0f", NameSanitizer.sanitize("\u2764\ufe0f", 64));
    }

    @Test public void truncationDoesNotSplitAFlag() {
        String de = "🇩🇪";                                    // 🇩🇪 = 2 code points
        // 3 code points allowed: "x" + flag fits exactly.
        assertEquals("x" + de, NameSanitizer.sanitize("x" + de + de, 3));
        // 2 allowed: cutting after "x" + first half of the flag would split it → the flag is dropped.
        assertEquals("x", NameSanitizer.sanitize("x" + de, 2));
    }

    @Test public void truncationDoesNotSplitZwjOrModifiers() {
        String thumbsTone = "👍🏽";                            // 👍🏽 base + skin tone
        assertEquals("ab", NameSanitizer.sanitize("ab" + thumbsTone, 3));
        String family = "👨‍👩";                          // 👨‍👩
        assertEquals("a", NameSanitizer.sanitize("a" + family, 3));
    }

    @Test public void limitInCodePoints() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 70; i++) sb.append('ا');
        assertEquals(64, NameSanitizer.sanitize(sb.toString(), 64).codePointCount(0, 64));
    }
}
