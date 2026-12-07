package org.telegram.utils.proxy.lists;

import java.net.URI;

/**
 * SPEC §5.1 and §5.6 decisions that need no network: redirects, refresh schedule, backoff, mirrors, errors.
 * All times are wall-clock milliseconds (R24).
 */
public final class FetchPolicy {
    private FetchPolicy() {}

    public static final int MAX_REDIRECTS = 3;
    public static final int CONNECT_TIMEOUT_MS = 15_000;
    public static final int READ_TIMEOUT_MS = 15_000;
    /** Carries no device or app details (§5.1). */
    public static final String USER_AGENT = "TelegramProxyList/1";
    /** "Update now" is debounced (§5.1). */
    public static final long MANUAL_UPDATE_DEBOUNCE_MS = 10_000;

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long[] BACKOFF_MS = {15 * MINUTE, HOUR, 6 * HOUR};

    /** §5.6: what an update attempt can end with, besides success. */
    public enum Failure { NETWORK, HTTP, TOO_LARGE, NOT_A_LIST, ACCESS_ENDED, LIST_CAP, PROXY_CAP }

    /**
     * Resolves a redirect's Location against the URL that answered with it.
     * @return the absolute target, or null unless it is https, has a host and has no userinfo (§5.1).
     */
    public static String redirectTarget(String current, String location) {
        if (current == null || location == null || location.trim().isEmpty()) return null;
        try {
            URI next = new URI(current).resolve(new URI(location.trim()));
            if (next.getHost() == null) return null;
            return ProxyLink.validHttpsUrl(next.toString());
        } catch (Exception e) {
            return null;
        }
    }

    /** Backoff after the n-th failure in a row (n ≥ 1): 15 min, 1 h, then 6 h. */
    public static long backoffMs(int failStreak) {
        if (failStreak <= 0) return 0;
        return BACKOFF_MS[Math.min(failStreak, BACKOFF_MS.length) - 1];
    }

    /** The user's interval if set (> 0), else the list's meta (already clamped to 1–168 by the parser), else 6 h. */
    public static int intervalHours(int userHours, int metaHours) {
        int h = userHours > 0 ? userHours : metaHours > 0 ? metaHours : Limits.DEFAULT_UPDATE_HOURS;
        return Math.max(Limits.MIN_UPDATE_HOURS, Math.min(Limits.MAX_UPDATE_HOURS, h));
    }

    /**
     * When the next automatic refresh is due. After failures the backoff counts from the last attempt;
     * otherwise the interval counts from the last success. A list never updated is due at once.
     */
    public static long nextDueAt(long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours) {
        if (failStreak > 0) return lastAttemptAt + backoffMs(failStreak);
        if (lastUpdatedAt <= 0) return 0;
        return lastUpdatedAt + intervalHours * HOUR;
    }

    /** True when an automatic refresh is due. A negative delta (the clock moved back) counts as due (§5.1). */
    public static boolean isDue(long now, long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours) {
        long reference = failStreak > 0 ? lastAttemptAt : lastUpdatedAt;
        if (reference > now) return true;
        return now >= nextDueAt(lastUpdatedAt, lastAttemptAt, failStreak, intervalHours);
    }

    /**
     * A mirror is tried only after a network-level failure or timeout (httpCode &lt; 0) or a 5xx,
     * only if mirrors are known, and never for a personal list (§5.1, §5.7).
     */
    public static boolean mayTryMirror(boolean personal, int httpCode, int mirrorCount) {
        return !personal && mirrorCount > 0 && (httpCode < 0 || (httpCode >= 500 && httpCode <= 599));
    }

    /**
     * Content from a mirror is accepted only if it declares the same profile-channel as the last primary fetch;
     * "no channel" counts as a value too. Usernames compare case-insensitively.
     */
    public static boolean mirrorContentAccepted(String lastPrimaryChannel, String mirrorChannel) {
        if (lastPrimaryChannel == null) return mirrorChannel == null;
        return lastPrimaryChannel.equalsIgnoreCase(mirrorChannel);
    }

    /** §5.6: an HTTP error status; 401, 403 and 410 from a personal list mean the member's access ended. */
    public static Failure failureForHttp(int httpCode, boolean personal) {
        if (personal && (httpCode == 401 || httpCode == 403 || httpCode == 410)) return Failure.ACCESS_ENDED;
        return Failure.HTTP;
    }
}
