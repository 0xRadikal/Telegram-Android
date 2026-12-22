package org.telegram.utils.proxy.lists;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.SSLException;

/**
 * SPEC §5.1 and §5.6 decisions that need no network: redirects, refresh schedule, backoff, mirrors, errors.
 * All times are wall-clock milliseconds (R24).
 */
public final class FetchPolicy {
    private FetchPolicy() {}

    public static final int MAX_REDIRECTS = 3;
    public static final int CONNECT_TIMEOUT_MS = 15_000;
    public static final int READ_TIMEOUT_MS = 15_000;
    /**
     * One download, redirects included, gets at most this long (REVIEW R182). The per-read timeout never ends a link that
     * sends a few bytes every few seconds: a lab run's list sheet was still loading after 274 s at 7.5 bytes/s, and
     * every other list's download waited behind it on the one download thread.
     */
    public static final int TOTAL_TIMEOUT_MS = 60_000;
    /** A quick retry starts only if at least this much of a user-started download's minute is left (REVIEW R183). */
    public static final long MIN_ATTEMPT_MS = 10_000;
    /** Carries no device or app details (§5.1). */
    public static final String USER_AGENT = "TelegramProxyList/1";
    /** "Update now" is debounced (§5.1). */
    public static final long MANUAL_UPDATE_DEBOUNCE_MS = 10_000;

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    /** A list none of whose proxies answers is updated before its time, but at most this often (REVIEW R195). */
    public static final long EARLY_UPDATE_MS = 15 * MINUTE;
    /** The shortest time between two attempts at that: the network itself may be down. */
    public static final long EARLY_RETRY_MS = 3 * MINUTE;
    private static final long[] BACKOFF_MS = {15 * MINUTE, HOUR, 6 * HOUR};

    /** §5.6: what an update attempt can end with, besides success. */
    public enum Failure { NETWORK, HTTP, TOO_LARGE, NOT_A_LIST, ACCESS_ENDED, LIST_CAP, PROXY_CAP }

    /**
     * §5.6, finer: which network failure it was, so the message can say so and the log keeps the evidence
     * (a timeout, a DNS failure and a TLS failure point to different causes). REDIRECT is a refused redirect.
     */
    public enum NetworkKind { TIMEOUT, DNS, TLS, CONNECT, RESET, REDIRECT, OTHER }

    /** A user-started fetch (Add, Update now) retries quickly after these delays; background refreshes don't. */
    private static final long[] QUICK_RETRY_MS = {2_000, 5_000};
    /** The longest server-requested wait (Retry-After) that a user-started fetch waits out itself. */
    public static final long MAX_QUICK_WAIT_MS = 10_000;
    private static final long DAY = 24 * 60 * 60_000L;

    public static NetworkKind classify(IOException e) {
        if (e instanceof ListFetcher.PolicyException) return NetworkKind.REDIRECT;
        if (e instanceof SocketTimeoutException) return NetworkKind.TIMEOUT;
        if (e instanceof UnknownHostException) return NetworkKind.DNS;
        if (e instanceof SSLException) return NetworkKind.TLS;
        if (e instanceof ConnectException || e instanceof NoRouteToHostException) return NetworkKind.CONNECT;
        if (e instanceof SocketException || e instanceof EOFException) return NetworkKind.RESET;
        return NetworkKind.OTHER;
    }

    /**
     * Retry-After (RFC 9110: delta-seconds or an HTTP-date) as a delay from now, capped at one day.
     * @return the delay in ms, or -1 if the header is absent or invalid
     */
    public static long retryAfterMs(String value, long now) {
        if (value == null) return -1;
        String v = value.trim();
        if (v.isEmpty()) return -1;
        boolean digits = true;
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) < '0' || v.charAt(i) > '9') { digits = false; break; }
        }
        if (digits) return v.length() > 9 ? DAY : Math.min(DAY, Long.parseLong(v) * 1000L);
        try {
            SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("GMT"));
            format.setLenient(false);
            return Math.max(0, Math.min(DAY, format.parse(v).getTime() - now));
        } catch (ParseException e) {
            return -1;
        }
    }

    /**
     * For a fetch the user waits for (Add, Update now): how long to wait before retrying, or -1 to give up.
     * Network errors and 5xx get up to two quick retries (2 s, 5 s). A 429 is retried only when the server says how
     * long to wait and that wait is short; GitHub asks clients not to retry earlier (its unauthenticated limits on
     * raw.githubusercontent.com, changelog 2025-05-08). A refused redirect, 4xx and bad content are not retried.
     */
    public static long quickRetryDelayMs(int retriesDone, Failure failure, NetworkKind kind, int httpCode, long retryAfterMs) {
        if (retriesDone < 0 || retriesDone >= QUICK_RETRY_MS.length) return -1;
        if (failure == Failure.NETWORK) return kind == NetworkKind.REDIRECT ? -1 : QUICK_RETRY_MS[retriesDone];
        if (failure != Failure.HTTP) return -1;
        if (httpCode == 429) return retryAfterMs >= 0 && retryAfterMs <= MAX_QUICK_WAIT_MS ? Math.max(1_000, retryAfterMs) : -1;
        if (httpCode >= 500 && httpCode <= 599) {
            if (retryAfterMs > MAX_QUICK_WAIT_MS) return -1;
            return Math.max(QUICK_RETRY_MS[retriesDone], retryAfterMs);
        }
        return -1;
    }

    /** A list this long that came within {@link CheckPace#QUICK_MS} proves a link of some 40 kbit/s and more. */
    public static final int QUICK_LIST_BYTES = 8 * 1024;

    /**
     * Whether a download shows that the link is quick (REVIEW R189): the list itself (not a 304, which is a few bytes),
     * long enough to say something, at once. Its proxies that stay silent are then dead, not starved by each other.
     */
    public static boolean cameQuickly(int httpCode, int bytes, long tookMs) {
        return httpCode == 200 && bytes >= QUICK_LIST_BYTES && tookMs <= CheckPace.QUICK_MS;
    }

    /**
     * The limit of the next attempt of a user-started download (REVIEW R183). Its attempts and the waits between them
     * share one TOTAL_TIMEOUT_MS: each attempt on a throttled link may use the whole minute, so three of them kept a
     * list's sheet loading for three.
     * @param spentMs time since the first attempt started, a wait before this attempt included
     * @return what is left of the minute, or -1 if less than MIN_ATTEMPT_MS is left: no more attempts
     */
    public static long attemptLimitMs(long spentMs) {
        final long left = TOTAL_TIMEOUT_MS - Math.max(0, spentMs);
        return left >= MIN_ATTEMPT_MS ? left : -1;
    }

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
     * The update interval in minutes (REVIEW R140): the user's own choice if set (&gt; 0; at least 15 minutes, at most a
     * week), else the list's profile-update-interval, else 6 hours. {@code userHours} is the older, hour-based field.
     */
    public static int intervalMinutes(int userMinutes, int userHours, int metaHours) {
        if (userMinutes > 0) return Math.max(Limits.MIN_UPDATE_MINUTES, Math.min(Limits.MAX_UPDATE_MINUTES, userMinutes));
        return intervalHours(userHours, metaHours) * 60;
    }

    /**
     * When the next automatic refresh is due. After failures the backoff counts from the last attempt;
     * otherwise the interval counts from the last success. A list never updated is due at once.
     */
    public static long nextDueAt(long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours) {
        return nextDueAt(lastUpdatedAt, lastAttemptAt, failStreak, intervalHours, 0);
    }

    /** As above, and never before a server-requested time (Retry-After), unless that time is over a day away. */
    public static long nextDueAt(long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours, long retryNotBefore) {
        return nextDueAtMinutes(lastUpdatedAt, lastAttemptAt, failStreak, intervalHours * 60, retryNotBefore);
    }

    /** {@link #nextDueAt}, with the interval in minutes. */
    public static long nextDueAtMinutes(long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalMinutes, long retryNotBefore) {
        long due;
        if (failStreak > 0) due = lastAttemptAt + backoffMs(failStreak);
        else if (lastUpdatedAt <= 0) due = 0;
        else due = lastUpdatedAt + intervalMinutes * MINUTE;
        return retryNotBefore > due && retryNotBefore - due <= DAY ? retryNotBefore : due;
    }

    /** True when an automatic refresh is due. A negative delta (the clock moved back) counts as due (§5.1). */
    public static boolean isDue(long now, long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours) {
        return isDue(now, lastUpdatedAt, lastAttemptAt, failStreak, intervalHours, 0);
    }

    public static boolean isDue(long now, long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalHours, long retryNotBefore) {
        return isDueMinutes(now, lastUpdatedAt, lastAttemptAt, failStreak, intervalHours * 60, retryNotBefore);
    }

    /** {@link #isDue}, with the interval in minutes. */
    public static boolean isDueMinutes(long now, long lastUpdatedAt, long lastAttemptAt, int failStreak, int intervalMinutes, long retryNotBefore) {
        long reference = failStreak > 0 ? lastAttemptAt : lastUpdatedAt;
        if (reference > now) return true;
        return now >= nextDueAtMinutes(lastUpdatedAt, lastAttemptAt, failStreak, intervalMinutes, retryNotBefore);
    }

    /**
     * Whether a list none of whose proxies answers may be updated now, before its time (REVIEW R195): they may have been
     * blocked since its last update, the next one may be hours away, and its source may have new ones by now.
     * @param lastTriedAt when its last update started, on time or early; 0: never
     */
    public static boolean isEarlyDue(long now, long lastUpdatedAt, long lastTriedAt, long retryNotBefore) {
        if (retryNotBefore > now && retryNotBefore - now <= DAY) return false; // the server asked for it (Retry-After)
        return passed(now, lastUpdatedAt, EARLY_UPDATE_MS) && passed(now, lastTriedAt, EARLY_RETRY_MS);
    }

    /** At least this long since then; a time in the future (the clock moved back) counts as long ago. */
    private static boolean passed(long now, long since, long ms) {
        return since > now || now - since >= ms;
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
