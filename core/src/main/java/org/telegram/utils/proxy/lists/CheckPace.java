package org.telegram.utils.proxy.lists;

import java.util.ArrayDeque;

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
 *   <li>An answer near the engine's limit ({@link #SLOW_MS}, for a fake-TLS proxy {@link #SLOW_HEAVY_MS}) halves the
 *   pace, never under {@link #MIN}; every second one with room to spare ({@link #FAST_MS}, {@link #FAST_HEAVY_MS}) adds
 *   one check, if the pace was used: checks that answered in the same time must have filled it but for one place. An
 *   answer beside dead proxies had the link to itself, and says nothing about more.</li>
 *   <li>While nothing answers, each check that ends in silence gives its place back, down to MIN. If MIN at once get no
 *   answer for {@link #TRIAL_MS} either, it is not our load: back to full speed until something answers. A link that
 *   has answered, but slowly, gets twice as long: eight at once would only silence it again.</li>
 *   <li>An answer within {@link #QUICK_MS} proves the link for {@link #TRUST_MS}, because eight checks of its size fit
 *   into the engine's 10 s; so does a list that came quickly. Slow answers and silence are then the proxies' own. But a
 *   phone may fall back to GPRS a moment later, and then eight at once get few answers, and late ones. {@link #DISPROOF}
 *   signs of that since the last quick answer put the proof in doubt (REVIEW R210): an answer near the engine's limit, or
 *   silence of a proxy that had answered the last time. Then the app asks the proxy that gave the proof once more. If that
 *   answers as quickly, the others have been blocked, and all goes on; if not, the proof is over ({@link #disprove}), and
 *   the trial of rule 2 is a short one.</li>
 *   <li>At a reduced pace a fake-TLS check counts as two, because it moves three times the bytes of a plain one (run
 *   50920962642: with every check counted alike, plain proxies set a pace at which 12 of 34 fake-TLS ones failed). A
 *   plain check that has been silent for half as long again as plain answers take is not counted: it is dead, and
 *   holds nobody up.</li>
 * </ol>
 * The numbers come from a model of the link (tools/check-pace/model.py), which has the same rule and is replayed
 * against this class. Pure bookkeeping on a monotonic clock in ms; not thread-safe (the app: the UI thread).
 */
public final class CheckPace {
    /** Never fewer checks at once than this. */
    public static final int MIN = 2;
    /** At a reduced pace a fake-TLS check counts as this many. */
    public static final int HEAVY = 2;
    /** An answer this slow is near the engine's limit (10 s, and a new start 5 s after the request): too many at once. */
    public static final long SLOW_MS = 6_000;
    public static final long SLOW_HEAVY_MS = 8_000;
    /** An answer this fast leaves room for more. */
    public static final long FAST_MS = 3_000;
    public static final long FAST_HEAVY_MS = 5_000;
    /**
     * An answer this fast proves the link: eight checks like it end within 10 s. It was 1.5 s while a check was one question. With the further ones
     * (R250) a check moves twice the bytes, and a single one on EDGE takes 1.4 s: 26 of 99 working proxies were called dead there (run 52385661764).
     */
    public static final long QUICK_MS = 1_200;
    /** A failure this late is silence (the engine's limit is 10 s); an earlier one would be a refusal, no silence. */
    public static final long SILENT_MS = 9_000;
    /** How long MIN checks at once may get no answer before the silence is not blamed on our own load. */
    public static final long TRIAL_MS = 40_000;
    /** How long a quick answer, or a list that came quickly, proves the link. */
    public static final long TRUST_MS = 180_000;
    /** So many signs against the proof: is the link still what it was? */
    public static final int DISPROOF = 4;
    /** How long the trial of MIN checks at once lasts if it is not: the proxies may have been blocked all the same. */
    public static final long TRIAL_AFTER_PROOF_MS = 20_000;

    private static final long NEVER = Long.MIN_VALUE / 4;

    private final int max;
    private int halves;                      // the pace, in half checks
    private int silent;                      // checks that ended in silence since the last answer
    private long cutAt = NEVER;              // when the pace last went down: checks started before it ran at the old one
    private long lastAnswerAt = NEVER;
    private long quickAt = NEVER;
    private int signs;                       // against the proof, since the last quick answer
    private boolean inDoubt;                 // there were DISPROOF of them
    private boolean disproved;               // the proof was ended for that, and nothing has answered since
    private long trialSince = NEVER;         // since when MIN at once have been getting no answer
    private boolean notOurLoad;
    private long plainTakesMs;               // plain answers at the reduced pace, the slowest lately; 0: none yet
    private boolean slowly;                  // the last answer was not a quick one
    /** Of the last answers, which were rather quick ones: a bit each, the last one lowest. */
    private int lastOnes, quickOnes;
    private static final int LAST_ONES = 8;
    private static final long RATHER_QUICK_MS = 1_500;
    /** The latest answers, {when, weight}: as far back as a check with room to spare may have started. */
    private final ArrayDeque<long[]> answers = new ArrayDeque<>();

    /** @param max checks at once on a network that carries them */
    public CheckPace(int max) {
        if (max < MIN) throw new IllegalArgumentException("max < " + MIN);
        this.max = max;
        this.halves = 2 * max;
    }

    /** How many (plain) checks may run at once now, {@link #MIN} to max. */
    public int limit() {
        return Math.max(MIN, halves / 2 - silent);
    }

    /** A quick answer, or a list that came quickly, has shown in the last {@link #TRUST_MS} what the link can carry. */
    public boolean isQuick(long now) {
        return now - quickAt < TRUST_MS;
    }

    /**
     * And it goes on being quick: at least half of the last answers were, or nearly so. One quick answer on EDGE, beside checks that were silent for the link's sake,
     * let fourteen run at once, and 9 of 100 working proxies were called dead for a while (REVIEW R252, emulator run 52376170702).
     */
    public boolean staysQuick(long now) {
        return isQuick(now) && 2 * Integer.bitCount(quickOnes) >= lastOnes;
    }

    /** At a reduced pace, a plain check running for longer than this is not counted; Long.MAX_VALUE: every one is. */
    public long patienceMs() {
        if (limit() >= max || plainTakesMs == 0) return Long.MAX_VALUE;
        return Math.max(SLOW_MS, plainTakesMs * 3 / 2);
    }

    /**
     * A check has ended. Not for WEB proxies: theirs run one at a time and take up to 30 s by nature.
     * @param heavy  a fake-TLS proxy's
     * @param worked the proxy had answered the last time: its silence is news
     */
    public void finished(long startedAt, long now, boolean answered, boolean heavy, boolean worked) {
        final long took = now - startedAt;
        if (isQuick(now) && quickAt < startedAt && (answered ? took >= (heavy ? SLOW_HEAVY_MS : SLOW_MS) : worked && took >= SILENT_MS)) {
            if (++signs >= DISPROOF) inDoubt = true;
        }
        if (answered) {
            lastAnswerAt = now;
            disproved = false;
            trialSince = NEVER;
            notOurLoad = false;
            slowly = took > QUICK_MS;
            lastOnes = Math.min(LAST_ONES, lastOnes + 1);
            quickOnes = (quickOnes << 1 | (took > RATHER_QUICK_MS ? 0 : 1)) & (1 << LAST_ONES) - 1;
            // One quick answer may be luck where a slow one has lowered the pace a moment ago: then half of the last ones have to be quick. On EDGE, while another
            // app loaded something, one of them brought eight at once back, and 13 of 100 working proxies were called dead for a while (REVIEW R250, run 52429535885).
            if (!slowly && (now - cutAt >= TRUST_MS || 2 * Integer.bitCount(quickOnes) >= lastOnes)) {
                linkIsQuick(now);
                return;
            }
            while (!answers.isEmpty() && now - answers.peekFirst()[0] >= FAST_HEAVY_MS) answers.removeFirst();
            answers.addLast(new long[] {now, heavy ? HEAVY : 1});
            if (silent > 0) {
                slower(now, limit()); // it answered at the pace that silence had left
                silent = 0;
            }
            if (startedAt < cutAt) return; // at the old pace: it says nothing about this one
            if (!heavy) plainTakesMs = Math.max(took, plainTakesMs * 4 / 5);
            if (took >= (heavy ? SLOW_HEAVY_MS : SLOW_MS)) {
                if (halves / 2 > MIN && !isQuick(now)) slower(now, Math.max(MIN, halves / 4));
            } else if (took <= (heavy ? FAST_HEAVY_MS : FAST_MS) && halves < 2 * max && answeredSince(startedAt) >= halves / 2 - 1) {
                halves++;
            }
            return;
        }
        if (took < SILENT_MS || lastAnswerAt >= startedAt || isQuick(now) || notOurLoad) {
            return; // refused, or others answered meanwhile, or the link is proven: the proxy is dead
        }
        if (trialSince != NEVER && now - trialSince >= (disproved ? TRIAL_AFTER_PROOF_MS : (slowly ? 2 : 1) * TRIAL_MS)) {
            halves = 2 * max;
            silent = 0;
            trialSince = NEVER;
            notOurLoad = true;
            return;
        }
        if (silent < max) silent++;
        if (limit() == MIN && trialSince == NEVER) trialSince = now;
    }

    /** What the checks weigh that have answered since then: they shared the link with one that started then. */
    private int answeredSince(long at) {
        int n = 0;
        for (long[] a : answers) if (a[0] > at) n += (int) a[1];
        return n;
    }

    private void slower(long now, int to) {
        halves = 2 * to;
        cutAt = now;
        plainTakesMs = 0;
    }

    /**
     * A quick answer shows it, and so does a list of some size that came at once: the link is quick, now and for
     * {@link #TRUST_MS}. Whatever had lowered the pace until now was the proxies' own silence (REVIEW R198: eight dead ones
     * had, and the working ones that the list then brought waited ten seconds for a place).
     */
    public void linkIsQuick(long now) {
        quickAt = now;
        signs = 0;
        inDoubt = false;
        disproved = false;
        halves = 2 * max;
        silent = 0;
        trialSince = NEVER;
        slowly = false;
    }

    /** Whether the proxy that gave the proof should be asked again: {@link #linkIsQuick} if it answers quickly, else {@link #disprove}. */
    public boolean inDoubt() {
        return inDoubt;
    }

    /** It did not, or there is nobody to ask. */
    public void disprove() {
        if (!inDoubt) return;
        inDoubt = false;
        quickAt = NEVER;
        disproved = true;
    }

    /** Another network (Wi-Fi to mobile data): nothing learned about the old one holds. */
    public void reset() {
        halves = 2 * max;
        silent = 0;
        cutAt = NEVER;
        lastAnswerAt = NEVER;
        quickAt = NEVER;
        inDoubt = false;
        disproved = false;
        trialSince = NEVER;
        notOurLoad = false;
        plainTakesMs = 0;
        slowly = false;
        lastOnes = quickOnes = 0;
        answers.clear();
    }
}
