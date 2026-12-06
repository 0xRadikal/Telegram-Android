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
