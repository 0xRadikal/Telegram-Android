package org.telegram.utils.proxy.lists;

/**
 * SPEC §2 receiver rule 3: names and titles shown in the UI.
 * Removes C0/C1 controls, line separators, halves of characters and the bidi embedding/override/isolate controls
 * (spoofing), keeps ZWNJ/ZWJ (Persian text and emoji sequences need them), trims, and truncates to N code points without splitting
 * a flag pair, a ZWJ sequence, a variation selector, a skin-tone modifier, a keycap or a combining mark.
 * Deterministic and independent of the platform's BreakIterator (JDK and Android ICU differ).
 */
public final class NameSanitizer {
    private NameSanitizer() {}

    private static final int ZWJ = 0x200D;

    /** @return the cleaned text, or null when nothing visible is left. */
    public static String sanitize(String s, int maxCodePoints) {
        if (s == null) {
            return null;
        }
        int[] all = new int[s.length()];
        int n = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (!isRemoved(cp)) {
                all[n++] = cp;
            }
        }
        int[] cps = all;
        int start = 0, end = n;
        while (start < end && isSpace(cps[start])) start++;
        while (end > start && isSpace(cps[end - 1])) end--;
        if (end - start > maxCodePoints) {
            int cut = start + maxCodePoints;
            // Do not leave a dangling joiner or cut in front of something that extends the previous character.
            while (cut > start && (isExtend(cps[cut]) || cps[cut - 1] == ZWJ)) {
                cut--;
            }
            // Do not split a regional-indicator pair (a flag).
            if (cut > start && cut < end && isRegionalIndicator(cps[cut]) && isRegionalIndicator(cps[cut - 1])) {
                int run = 0;
                for (int i = cut - 1; i >= start && isRegionalIndicator(cps[i]); i--) run++;
                if (run % 2 == 1) cut--;
            }
            end = cut;
            while (end > start && isSpace(cps[end - 1])) end--;
        }
        for (int i = start; i < end; i++) {
            if (isVisible(cps[i])) {
                return new String(cps, start, end - start);
            }
        }
        return null;
    }

    static boolean isRemoved(int cp) {
        return cp <= 0x1F || (cp >= 0x7F && cp <= 0x9F)          // C0, DEL, C1 (includes CR/LF/TAB)
                || cp == 0x2028 || cp == 0x2029                   // line and paragraph separator, which break a line as well
                || (cp >= 0x202A && cp <= 0x202E)                 // LRE RLE PDF LRO RLO
                || (cp >= 0x2066 && cp <= 0x2069)                 // LRI RLI FSI PDI
                || (cp >= 0xD800 && cp <= 0xDFFF);                // half of a pair, from an escape in a JSON list: no character
    }

    /**
     * Whether it leaves anything on the screen. A name of characters that do not is none (REVIEW R220): a list with such a
     * title had an empty tab, a proxy an empty row in place of its address.
     */
    private static boolean isVisible(int cp) {
        return !isSpace(cp) && Character.getType(cp) != Character.FORMAT      // ZWNJ, zero-width spaces, direction marks, BOM
                && cp != 0x3164 && cp != 0xFFA0 && cp != 0x115F && cp != 0x1160 // Hangul fillers
                && cp != 0x2800 && cp != 0x034F                                 // Braille blank, grapheme joiner
                && !(cp >= 0xFE00 && cp <= 0xFE0F);                             // variation selectors
    }

    private static boolean isSpace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    private static boolean isRegionalIndicator(int cp) {
        return cp >= 0x1F1E6 && cp <= 0x1F1FF;
    }

    private static boolean isExtend(int cp) {
        if (cp == ZWJ || cp == 0x20E3) return true;                       // joiner, combining keycap
        if (cp >= 0xFE00 && cp <= 0xFE0F) return true;                    // variation selectors
        if (cp >= 0x1F3FB && cp <= 0x1F3FF) return true;                  // skin-tone modifiers
        if (cp >= 0xE0020 && cp <= 0xE007F) return true;                  // tag characters (subdivision flags)
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }
}
