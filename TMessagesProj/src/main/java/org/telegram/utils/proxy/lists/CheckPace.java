package org.telegram.utils.proxy.lists;

/**
 * SPEC §5.4 (REVIEW R189): how many proxy checks run at once on the network as it is now.
 * <p>
 * Eight at once are right on most networks. On a slow link they share it: on 28 kbit/s (GPRS, or a network throttled
 * to it) eight checks need more than the engine's 10 s together, every one of them fails, and the second tries fail the
 * same way. Emulator run 50910221353: 63 of 100 working proxies shown as Unavailable; the four of them that were
 * checked one at a time on the same link all answered, in 1.9 to 6 s. But most time-outs are no such thing: they are
 * blocked proxies, and a list full of them must not become slow. So the pace goes down only when the link itself shows
 * that it cannot carry it:
 * <ol>
 *   <li>An answer that took {@link #SLOW_MS} or more halves the number of checks at once, never under {@link #MIN};
 *   one within {@link #FAST_MS} adds one.</li>
 *   <li>While nothing answers, each check that ends in silence gives its place back, down to MIN. If MIN at once get no
 *   answer for {@link #TRIAL_MS} either, it is not our load: back to full speed until something answers.</li>
 *   <li>An answer within {@link #QUICK_MS} proves the link for {@link #TRUST_MS}, because eight checks of its size fit
 *   into the engine's 10 s; so does a list that came quickly. Slow answers and silence are then the proxies' own.</li>
 *   <li>At a reduced pace a check that has been silent for half as long again as answers take is not counted: it is
 *   dead, and holds nobody up.</li>
 * </ol>
 * The numbers come from a model of the link (tools/check-pace/model.py), which has the same rule and is replayed
 * against this class. Pure bookkeeping on a monotonic clock in ms; not thread-safe (the app: the UI thread).
 */
public final class CheckPace {
    /** Never fewer checks at once than this. */
    public static final int MIN = 2;
    /** An answer this slow is near the engine's 10 s: too many checks share the link. */
    public static final long SLOW_MS = 6_000;
    /** An answer this fast leaves room for one more check. */
    public static final long FAST_MS = 3_000;
    /** An answer this fast proves the link: eight checks like it end within 10 s. */
    public static final long QUICK_MS = 1_500;
    /** A failure this late is silence (the engine's limit is 10 s); an earlier one is an answer of its own: refused, reset. */
    public static final long SILENT_MS = 9_000;
    /** How long MIN checks at once may get no answer before the silence is not blamed on our own load. */
    public static final long TRIAL_MS = 40_000;
    /** How long a quick answer, or a list that came quickly, proves the link. */
    public static final long TRUST_MS = 90_000;

    private static final long NEVER = Long.MIN_VALUE / 4;

    private final int max;
    private int allowed;
    private int silent;                      // checks that ended in silence since the last answer
    private long cutAt = NEVER;              // when the pace last went down: checks started before it ran at the old one
    private long lastAnswerAt = NEVER;
    private long quickAt = NEVER;
    private long trialSince = NEVER;         // since when MIN at once have been getting no answer
    private boolean notOurLoad;
    private long answersTakeMs;              // at the reduced pace, the slowest lately; 0: none yet

    /** @param max checks at once on a network that carries them */
    public CheckPace(int max) {
        if (max < MIN) throw new IllegalArgumentException("max < " + MIN);
        this.max = max;
        this.allowed = max;
    }

    /** How many checks may run at once now, {@link #MIN} to max. */
    public int limit() {
        return Math.max(MIN, allowed - silent);
    }

    /** At a reduced pace, a check running for longer than this is not counted any more; Long.MAX_VALUE: every one is. */
    public long patienceMs() {
        if (limit() >= max || answersTakeMs == 0) return Long.MAX_VALUE;
        return Math.max(SLOW_MS, answersTakeMs * 3 / 2);
    }

    /** A check has ended. Not for WEB proxies: theirs run one at a time and take up to 30 s by nature. */
    public void finished(long startedAt, long now, boolean answered) {
        final long took = now - startedAt;
        if (answered) {
            lastAnswerAt = now;
            trialSince = NEVER;
            notOurLoad = false;
            if (took <= QUICK_MS) {
                quickAt = now;
                allowed = max;
                silent = 0;
                return;
            }
            if (silent > 0) {
                slower(now, limit()); // it answered at the pace that silence had left
                silent = 0;
            }
            if (startedAt < cutAt) return; // at the old pace: it says nothing about this one
            answersTakeMs = Math.max(took, answersTakeMs * 4 / 5);
            if (took >= SLOW_MS) {
                if (allowed > MIN && now - quickAt >= TRUST_MS) slower(now, Math.max(MIN, allowed / 2));
            } else if (took <= FAST_MS && allowed < max) {
                allowed++;
            }
            return;
        }
        if (took < SILENT_MS || lastAnswerAt >= startedAt || now - quickAt < TRUST_MS || notOurLoad) {
            return; // refused, or others answered meanwhile, or the link is proven: the proxy is dead
        }
        if (trialSince != NEVER && now - trialSince >= TRIAL_MS) {
            allowed = max;
            silent = 0;
            trialSince = NEVER;
            notOurLoad = true;
            return;
        }
        if (silent < max) silent++;
        if (limit() == MIN && trialSince == NEVER) trialSince = now;
    }

    private void slower(long now, int to) {
        allowed = to;
        cutAt = now;
        answersTakeMs = 0;
    }

    /** Other evidence that the link is quick: a list of some size came at once. */
    public void linkIsQuick(long now) {
        quickAt = now;
    }

    /** Another network (Wi-Fi to mobile data): nothing learned about the old one holds. */
    public void reset() {
        allowed = max;
        silent = 0;
        cutAt = NEVER;
        lastAnswerAt = NEVER;
        quickAt = NEVER;
        trialSince = NEVER;
        notOurLoad = false;
        answersTakeMs = 0;
    }
}
