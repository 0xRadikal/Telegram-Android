package org.telegram.utils.proxy.lists;

/**
 * Hard limits from SPEC.md (§2, §4, §5, §11). Kept in one place so that the Android adapter and the tests agree.
 * Pure Java: no android.* imports anywhere in this package, so it runs in JVM unit tests unchanged.
 */
public final class Limits {
    private Limits() {}

    /** §5.1: body limit, counted after decompression. */
    public static final int MAX_BODY_BYTES = 512 * 1024;
    /** §4: longer lines are skipped and counted. Counted in UTF-16 chars. */
    public static final int MAX_LINE_CHARS = 4096;
    /** §5.2: the first valid entries win. */
    public static final int MAX_ENTRIES_PER_LIST = 200;
    public static final int MAX_LISTS = 20;
    public static final int MAX_TOTAL_PROXIES = 1000;
    /** §2: proxy names and list titles. */
    public static final int MAX_NAME_CODE_POINTS = 64;
    /** §4.3: announce text. */
    public static final int MAX_ANNOUNCE_CODE_POINTS = 200;
    /** §2: `list` parameter and list URLs. */
    public static final int MAX_URL_CHARS = 2048;
    /** §11.3: featured sponsored placements per list. */
    public static final int MAX_PLACEMENTS = 3;
    /** §4.3 */
    public static final int MAX_RELATED = 20;
    public static final int MAX_MIRRORS = 3;
    /** Bounded JSON nesting: Android's org.json recurses without a limit (AOSP JSONTokener.nextValue). */
    public static final int MAX_JSON_DEPTH = 32;
    /** §4.3 profile-update-interval, in hours. */
    public static final int MIN_UPDATE_HOURS = 1;
    public static final int MAX_UPDATE_HOURS = 168;
    public static final int DEFAULT_UPDATE_HOURS = 6;
    /** The user's own update interval (REVIEW R140), in minutes: at least 15 minutes, at most a week. */
    public static final int MIN_UPDATE_MINUTES = 15;
    public static final int MAX_UPDATE_MINUTES = MAX_UPDATE_HOURS * 60;
    /** §5.4: failover tests this many best candidates before expanding. */
    public static final int FAILOVER_TOP_N = 8;
    /** §11.3 rule 5: sponsored tie-break band. */
    public static final double SPONSOR_BAND_RATIO = 1.25;
    public static final int SPONSOR_BAND_ABS_MS = 150;
    /**
     * §5.4: "Remove unavailable" takes a proxy once this many of its checks in a row are stored as failed. Since round 12
     * a failure is stored only after a second try (or when the proxy failed before), so one stored failure is already
     * two failed checks in a row. It was 3 (REVIEW R169): after a list's first check its dead proxies had 1, and the
     * action stayed empty for two more rounds of checks while their rows said "Unavailable".
     */
    public static final int UNAVAILABLE_AFTER_FAILURES = 1;
}
