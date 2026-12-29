package org.telegram.messenger;

import android.content.SharedPreferences;
import android.os.SystemClock;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.CheckAnswer;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ProxyRotationController implements NotificationCenter.NotificationCenterDelegate {
    private final static ProxyRotationController INSTANCE = new ProxyRotationController();

    public final static int DEFAULT_TIMEOUT_INDEX = 1;
    public final static List<Integer> ROTATION_TIMEOUTS = Arrays.asList(
            5, 10, 15, 30, 60
    );

    // Proxy Lists (SPEC §5.4, §5.5): the candidates are the current proxy's lists, best first (FailoverPlanner);
    // the first 8 are checked, and only if all of them fail the best 8 of the other lists (REVIEW R202), then the rest.
    // Checks go through ProxyCheckScheduler.
    //
    // When to switch. The rotation timeout starts when the connection to the proxy drops. With tgnet's MTProto engine
    // (ConnectionsManagerEngine.cpp engineApplyConnectionState) "connected" means the transport is connected, before
    // any answer: a proxy that accepts the connection and then fails (a wrong secret, a proxy that cuts MTProto) goes
    // back to "connected" for a few seconds after each drop (REVIEW R112). So "connected" does not stop the timeout.
    //
    // Round 12 (the owner: "on some networks it keeps disconnecting and reconnecting"): the connection state is no
    // verdict at all. Before, a proxy still connecting when the timeout ran out counted as down, and on a network
    // where connecting takes longer than the timeout (5 s, the owner's setting) every proxy was "down" in turn: the
    // simulator counted 24 switches in 2 minutes. Now, when the timeout runs out:
    //   - the current proxy is checked, and the candidates 3 s later. With the engine a dead proxy's check runs its
    //     whole 10 s, so theirs are there in time, and a drop the proxy survives costs one check, not nine (REVIEW
    //     R190). Without the engine they are checked at the same time. Results younger than 2 minutes save checks: a
    //     failure is reused, and of the proxies that answered only the fastest two are asked again, and the others once
    //     these have failed or been silent for 2 s;
    //   - it is kept if it answers (stickiness, §5.5: a working proxy is never switched away from). Still not
    //     connected afterwards, it is looked at again later, waiting twice as long each time (up to a minute);
    //   - it is left for the best candidate that answered in this round, and only if its own check failed, or gave no
    //     answer within 12 s while still not connected. Nothing answers (a dead network): nothing switches. If an outage
    //     may have made its check fail, it is asked once more, now that the network works (REVIEW R193), and given
    //     about as long as the others need (REVIEW R209);
    //   - a proxy that answers its checks but keeps dropping (3 drops, or kept-while-down rounds, in 3 minutes) is
    //     "unstable": the next round leaves it for a candidate that answered, at most once in 10 minutes.
    // Round 22 (the owner, in Iran: "every few seconds it disconnects"): a round asks each proxy not one question but so many that
    // a connection which does not last shows itself (CheckAnswer.HOLD_QUESTIONS). There the filter lets every connection through
    // most of the proxies fall silent after some forty packets, and through a few it does not. A proxy whose connection breaks off
    // works, for a while each time: it is left only for one whose connection lasts, and if there is none, the others are not asked
    // again for some minutes. One that is dead is left for the first that works, and then the search goes on from there.
    // Telegram reports its state only when it changes, and while nothing gets through it stays "connecting": a round that
    // found nothing used to be the last one, also when every proxy but the one in use worked again (REVIEW R194). Now
    // the proxy is looked at again as a kept one is, but such a round asks only eight candidates, in turn, until
    // something answers. A proxy that is down also gets its timeout when Auto-switch is turned on, when proxies are
    // added, and when the app comes back to the foreground, not only when the state changes.
    // Where proxies get blocked, a whole list may be dead hours before its next update, while its source has new ones
    // (REVIEW R195). So when the proxy in use has failed and nobody answers in its place, the lists are updated before
    // their time, and what is new is asked next.
    // In the background the state is no evidence either (tgnet without the engine suspends its connections there and
    // reports "connecting"); the same rules hold.
    private static final long CHECK_MS = 10_000;        // the engine's own check timeout
    private static final long VERDICT_WAIT_MS = 12_000; // a little more than that
    private static final long END_MS = 500;            // until its end is known here
    /**
     * The second check of a proxy that may have failed in an outage (R193) runs while others answer: if the proxy works,
     * it answers about as soon as they do. After four times the best one's time, or its own when it last worked, and at
     * least this, it is left (REVIEW R209). The engine's whole 10 s were a third of the time until the switch where a list
     * had been blocked as a whole. "Connected" is no reason to wait longer: in all four emulator runs with such a list the
     * silent proxies kept Telegram "connected" (R112). Of the working proxies in 44 runs, 0.2 % need longer than this on
     * ordinary networks, up to 7 % on the weakest.
     */
    private static final long SECOND_VERDICT_WAIT_MS = 5_000;
    /**
     * With the engine, the candidates wait this long for the current proxy's own answer (REVIEW R190). All at once, on a
     * slow link, their checks took the room its answer needed: twice in 30 s a proxy that Telegram had just reconnected
     * through "failed" and was left (emulator run 50910221353, a link of 12 kbit/s). It costs nothing: there a failed
     * check always ends at 10 s (459 of 459 in five runs), also when the proxy refuses the connection.
     */
    private static final long HEAD_START_MS = 3_000;
    /** So many of the candidates that answered within the last 2 minutes are asked again at first, the fastest ones. */
    private static final int ASK_AGAIN = 2;
    /** The others are asked if none has answered this long after those: they may share the fate of the proxy in use. */
    private static final long ASK_OTHERS_MS = 2_000;
    /**
     * The verdict on the proxy in use counts for this long (REVIEW R230). Where a long list was dead, the round found another one
     * after half a minute or more, and left a proxy that had been working again for most of that time. To ask it again costs 5 s, and
     * nothing where another list helps out: there the verdict is 4 s old.
     */
    private static final long OLD_VERDICT_MS = 15_000L;
    private static final long TROUBLE_WINDOW_MS = 3 * 60_000L;
    private static final int TROUBLE_LIMIT = 3;
    /**
     * From one that keeps dropping to the next: at once, then not within a minute, then two, four ... ten (ten each time until REVIEW
     * R250: one in six drops like that, R239, and the next may be another one). Where every connection drops it is the network, and to
     * and fro would only make it worse.
     */
    private static final long UNSTABLE_SWITCH_GAP_MS = 60_000L, UNSTABLE_SWITCH_GAP_MAX_MS = 10 * 60_000L;
    /** A connection that held this long: the next trouble is a new one. */
    private static final long UNSTABLE_OVER_MS = 5 * 60_000L;
    private static final long KEPT_RECHECK_MAX_MS = 60_000L;
    /**
     * A drop counts as trouble only after this long since the proxy was chosen or the network came back: those
     * reconnect by themselves (run 49175320708: a proxy change, a 3-second network loss and the reconnect after it
     * were counted as three drops, and a working proxy was left as "unstable").
     */
    private static final long SETTLE_MS = 10_000L;
    /** A drop followed this soon by "no network" was the network going away, not the proxy dropping. */
    private static final long NETWORK_LOSS_GAP_MS = 3_000L;
    /** A connection that held this long worked. With the engine a silenced proxy is "connected" too, but not for long. */
    static final long HELD_MS = 30_000L;
    /** Who has given no answer for no longer than this is not asked for a connection that lasts. */
    private static final long DEAD_MS = 30 * 60_000L;
    /** Auto-switch has just gone to a proxy whose connection breaks off, as the first that worked: the search goes on this soon. */
    private static final long GO_ON_MS = 1_000L;
    private static final long NEVER = Long.MIN_VALUE / 4;

    private boolean armed;                // the rotation timeout (or a later look at a kept proxy) is running
    private boolean isCurrentlyChecking;  // a failover round is running
    private boolean unstableRound;        // this round leaves the current proxy for any candidate that answers
    private boolean breakingRound;        // this round leaves it, if at all, for one whose connection lasts: its own breaks off
    private boolean batchesStarted;
    private SharedConfig.ProxyInfo roundProxy;
    private long roundStartedAt;          // elapsed
    private long askedAt;                 // elapsed time the current proxy's check was asked for
    private boolean askedAgain;           // that is its second check in this round (R193)
    private long verdictWaitMs;           // how long the current proxy's check may take
    private long verdictCount;            // the current proxy's result count when the round asked for its check
    private List<List<SharedConfig.ProxyInfo>> failoverBatches = Collections.emptyList();
    private int failoverBatch;
    private long batchStartedAt;          // elapsed
    private final ArrayDeque<Long> trouble = new ArrayDeque<>(); // drops and kept-while-down rounds (elapsed)
    private long lastUnstableSwitchAt = NEVER;
    private int unstableSwitches; // in a row
    private long keptDelayMs;             // the wait before a kept proxy that stays down is looked at again
    private boolean keptRecheck;          // the timer that runs is that later look (a connection cancels it)
    private long foundNothingAt = NEVER;  // the last round went through every candidate, and nobody answered (R194)
    private int foundNothingOn;           // the kind of network (Wi-Fi, mobile data) that round began on
    private int roundOn;                  // and the round that runs
    private long vainAt = NEVER;          // when the last round in vain ended, also if somebody has answered since
    private boolean roundOnAnswer;        // somebody had, before this round began: the network works
    private boolean noneAnswers;          // and that round was in vain, too: whoever answers now, it is no candidate (R221)
    private int nextCandidate;            // whose turn it is, while a round asks only a few
    private final Set<SharedConfig.ProxyInfo> askedInVain = new HashSet<>(); // the candidates since then: others are new
    private long connectedAt = NEVER;
    private long heldAt = NEVER;          // when a connection that had held for HELD_MS dropped
    private long droppedAt = NEVER;       // when Telegram's connection last dropped, however long it had held
    private int lastState = -1;
    private long settledAt = NEVER;       // elapsed time from which drops count (see SETTLE_MS)

    // R142, "Switch to the fastest" (under Auto-switch, off unless turned on): while connected, a check that shows a
    // proxy clearly faster than the one in use (ProxyListsController.isClearlyFaster) switches to it. Round 12: one
    // check is not enough (pings swing; two proxies whose pings swapped made it switch back and forth), so both are
    // checked again first, and the switch happens only if it is still clearly faster. Never within 10 minutes of the
    // user's own choice, and at most once in 10 minutes (was 2).
    private static final long USER_CHOICE_HOLD_MS = 10 * 60_000L;
    private static final long FASTER_SWITCH_GAP_MS = 10 * 60_000L;
    private static final long FASTER_REJECT_MS = 10 * 60_000L;
    /** At most one "check both again" per this time: a sweep of a slow proxy's list finds many faster ones. */
    private static final long CONFIRM_GAP_MS = 2 * 60_000L;
    private long lastUserChoiceAt = NEVER;
    private long lastFasterSwitchAt = NEVER;
    private long lastConfirmAt = NEVER;
    private SharedConfig.ProxyInfo confirming;        // the faster candidate being checked again
    private SharedConfig.ProxyInfo confirmingAgainst; // the proxy in use it is compared with
    private long confirmCountCandidate;
    private long confirmCountCurrent;
    private final Map<String, Long> fasterRejected = new HashMap<>(); // id -> when its confirmation failed (elapsed)
    private boolean switching; // this controller is switching: its own proxySettingsChanged is not the user's choice

    private final Runnable checkProxyAndSwitchRunnable = this::startRound;
    private final Runnable verdictDeadline = this::switchToAvailable;
    private final Runnable headStartOver = () -> {
        if (isCurrentlyChecking && !batchesStarted) {
            startFailoverBatch();
        }
    };
    private final Runnable askOthers = () -> askOthers(true);

    public static void init() {
        INSTANCE.initInternal();
    }

    /** Auto-switch was turned on or off, or its timeout changed: a proxy that is down gets the new timeout now (R194). */
    public static void onSettingsChanged() {
        INSTANCE.restartTimer();
    }

    /** The app is in front again (ProxyListsController hears it from LaunchActivity). */
    public static void onAppResumed() {
        INSTANCE.armIfDown();
    }

    private static boolean connectingToProxy() {
        return ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState() == ConnectionsManager.ConnectionStateConnectingToProxy;
    }

    private static boolean connected() {
        final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
    }

    /** Starts the rotation timeout, unless it runs already or a round is on. */
    private void arm() {
        if (isCurrentlyChecking || armed || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()) {
            return;
        }
        armed = true;
        // Not at once again after a look in vain: through a proxy that dies after its first answer Telegram is "connected" for a moment, on and on.
        final long delayMs = Math.max(ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout) * 1000L, keptDelayMs);
        FileLog.d("proxy lists: connection to the proxy dropped; auto-switch after " + delayMs / 1000 + " s");
        AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, delayMs);
    }

    /** The proxy is down and no timer runs, though no change of the state may follow: it gets its timeout (R194). */
    private void armIfDown() {
        if (isCurrentlyChecking || armed || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()
                || !somewhereToGo() || !connectingToProxy()) {
            return;
        }
        final int seconds = ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout);
        FileLog.d("proxy lists: the proxy is down; auto-switch after " + seconds + " s");
        lookAgain(seconds * 1000L);
    }

    /** There is another proxy, or a list may bring one: a channel's list may have only the proxy in use (R195). */
    private static boolean somewhereToGo() {
        return SharedConfig.proxyList.size() > 1 || ProxyListsController.mayBringProxies();
    }

    private void lookAgain(long delayMs) {
        armed = true;
        keptRecheck = true;
        AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
        AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, delayMs);
    }

    private void restartTimer() {
        if (isCurrentlyChecking) {
            switchToAvailable(); // ends the round if auto-switch was turned off
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
        armed = false;
        keptRecheck = false;
        keptDelayMs = 0;
        armIfDown();
    }

    private void startRound() {
        final boolean later = keptRecheck;
        armed = false;
        keptRecheck = false;
        if (!SharedConfig.isProxyEnabled() || !SharedConfig.proxyRotationEnabled || SharedConfig.currentProxy == null) {
            return;
        }
        if (later && ApplicationLoader.mainInterfacePaused) {
            return; // not in the background; it gets its timeout when the app is back in front
        }
        breakingRound = ProxyCheckScheduler.getInstance().breaksOff(SharedConfig.currentProxy);
        if (breakingRound && connected() && !someoneMayLast()) {
            FileLog.d("proxy lists: its connection breaks off, and nobody else's is known to be better");
            return;
        }
        if (connected() && trouble.size() < TROUBLE_LIMIT && ProxyCheckScheduler.getInstance().lasts(SharedConfig.currentProxy, CheckQueue.FRESH_MS)) {
            FileLog.d("proxy lists: connected, through a proxy whose connection was seen to last a moment ago");
            return;
        }
        isCurrentlyChecking = true;
        confirming = null; // its checks may be dropped when the round ends (R213)
        roundProxy = SharedConfig.currentProxy;
        verdictCount = ProxyCheckScheduler.getInstance().resultCount(roundProxy); // what it said before this round is no verdict
        roundStartedAt = SystemClock.elapsedRealtime();
        roundOnAnswer = vainAt > heldAt && ProxyCheckScheduler.getInstance().lastAnswerAt() > vainAt;
        roundOn = ApplicationLoader.getAutodownloadNetworkType();
        askedAgain = false;
        batchesStarted = false;
        failoverBatches = ProxyListsController.failoverBatches();
        failoverBatch = 0;
        final boolean few = nothingWorks();
        if (few) {
            failoverBatches = nextFew(failoverBatches);
        } else {
            somethingAnswers();
        }
        pruneTrouble(roundStartedAt);
        unstableRound = trouble.size() >= TROUBLE_LIMIT && roundStartedAt - lastUnstableSwitchAt >= unstableGap();
        FileLog.d("proxy lists: auto-switch round (" + (connected() ? "reconnected meanwhile" : "still connecting")
                + (ApplicationLoader.mainInterfacePaused ? ", in the background" : "")
                + (unstableRound ? ", unstable: " + trouble.size() + " drops in 3 min" : "") + "), "
                + (few ? "nothing answered so far: a few of the candidates" : failoverBatches.size() + " batches"));
        if (failoverBatches.isEmpty()) { // nothing to switch to: nothing to check either
            if (connected() || !ProxyListsController.mayBringProxies()) {
                endRound("no candidates");
            } else {
                foundNothing();
                ProxyListsController.getInstance().onNothingAnswers(true); // but the lists may bring somebody (R195)
            }
            return;
        }
        if (breakingRound && (connected() || ProxyCheckScheduler.getInstance().latestLatency(roundProxy, CheckQueue.FRESH_MS) > 0)) {
            startFailoverBatch(); // it works, and what is wrong with it is known: only the others have something to say
            return;
        }
        checkCurrent(VERDICT_WAIT_MS);
        if (!isCurrentlyChecking) {
            return; // it could not be checked, and the round is over: nobody else is asked
        }
        if (!ProxyCheckScheduler.getInstance().runsOnEngine()) {
            startFailoverBatch(); // its check may fail at once: they must be ready then
        } else {
            // Its check may be running already (its new row on the proxy screen asked for it when the user chose it). The
            // wait counts from there: else the others answer only in the last 3 s of that check, its failure looks like an
            // outage's, and a dead proxy was left after 21 s, not 11 (emulator run 51439537776, REVIEW R207).
            final long ahead = ProxyCheckScheduler.getInstance().runningFor(roundProxy);
            AndroidUtilities.runOnUIThread(headStartOver, Math.max(0, HEAD_START_MS - ahead));
        }
    }

    private void checkCurrent(long waitMs) {
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        askedAt = SystemClock.elapsedRealtime();
        verdictWaitMs = waitMs;
        verdictCount = scheduler.resultCount(roundProxy);
        FileLog.d("proxy lists: auto-switch: checking the current proxy " + ProxyCheckScheduler.tag(ProxyListsStore.identity(roundProxy.settings))
                + (askedAgain ? " again: the network may have been down" : ""));
        AndroidUtilities.cancelRunOnUIThread(verdictDeadline);
        AndroidUtilities.runOnUIThread(verdictDeadline, waitMs);
        scheduler.requestWithin(roundProxy, (int) Math.min(waitMs, CHECK_MS));
    }

    private void endRound(String why) {
        if (isCurrentlyChecking) {
            FileLog.d("proxy lists: auto-switch round ended: " + why);
            ProxyCheckScheduler.getInstance().failoverNeedsNoMore(null);
        }
        AndroidUtilities.cancelRunOnUIThread(verdictDeadline);
        AndroidUtilities.cancelRunOnUIThread(headStartOver);
        AndroidUtilities.cancelRunOnUIThread(askOthers);
        isCurrentlyChecking = false;
        unstableRound = false;
        breakingRound = false;
        batchesStarted = false;
        roundProxy = null;
    }

    private void foundNothing() {
        if (breakingRound) {
            endRound("no connection lasts");
            lookAgainLater("none better");
            return;
        }
        endRound("no working proxy");
        foundNothingAt = vainAt = SystemClock.elapsedRealtime();
        noneAnswers |= roundOnAnswer;
        foundNothingOn = roundOn; // the network may have changed meanwhile: then the next round asks all of them there
        for (List<SharedConfig.ProxyInfo> batch : failoverBatches) {
            askedInVain.addAll(batch);
        }
        lookAgainLater("nothing answers");
    }

    private void somethingAnswers() {
        foundNothingAt = NEVER;
        noneAnswers = false;
        nextCandidate = 0;
        askedInVain.clear();
    }

    /** Nothing answers, and a list's update has brought proxies nobody has asked: no need to wait for the later look. */
    private void lookAtNewOnes() {
        if (keptRecheck && foundNothingAt != NEVER && !without(askedInVain, ProxyListsController.failoverBatches()).isEmpty()) {
            lookAgain(0);
        }
    }

    /** The proxies that lists' updates have brought while this round ran are asked next, before the rest (R195). */
    private void insertNewOnes() {
        final Set<SharedConfig.ProxyInfo> known = new HashSet<>(askedInVain);
        for (List<SharedConfig.ProxyInfo> batch : failoverBatches) {
            known.addAll(batch);
        }
        failoverBatches.addAll(failoverBatch, without(known, ProxyListsController.failoverBatches()));
    }

    private static List<List<SharedConfig.ProxyInfo>> without(Set<SharedConfig.ProxyInfo> known, List<List<SharedConfig.ProxyInfo>> batches) {
        final List<List<SharedConfig.ProxyInfo>> left = new ArrayList<>();
        for (List<SharedConfig.ProxyInfo> batch : batches) {
            final List<SharedConfig.ProxyInfo> some = new ArrayList<>(batch);
            some.removeAll(known);
            if (!some.isEmpty()) {
                left.add(some);
            }
        }
        return left;
    }

    /**
     * Nobody answered in the last round, and it would be no other now: the network is of the same kind, and nothing has shown
     * since that it works. Or a second round has been in vain since somebody answered, and no candidate has. (REVIEW R221: one
     * that is no candidate, as its list's "Use for auto-switch" is off, answers whenever it is asked whether the network works,
     * and each time the next round began at once: a check every five seconds, for as long as every candidate was dead.)
     */
    private boolean nothingWorks() {
        return foundNothingAt > heldAt && foundNothingOn == ApplicationLoader.getAutodownloadNetworkType()
                && (foundNothingAt > ProxyCheckScheduler.getInstance().lastAnswerAt() || noneAnswers && !oneOfThemAnswered());
    }

    private boolean oneOfThemAnswered() {
        final long since = SystemClock.elapsedRealtime() - foundNothingAt + 1;
        for (SharedConfig.ProxyInfo info : askedInVain) {
            if (info.available && ProxyCheckScheduler.getInstance().latestLatency(info, since) > 0) {
                return true;
            }
        }
        return false;
    }

    /** After a whole round in vain, the later ones ask the new candidates, or else FAILOVER_TOP_N of them, in turn (R194). */
    private List<List<SharedConfig.ProxyInfo>> nextFew(List<List<SharedConfig.ProxyInfo>> batches) {
        final List<List<SharedConfig.ProxyInfo>> fresh = without(askedInVain, batches);
        if (!fresh.isEmpty()) {
            return fresh;
        }
        final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
        for (List<SharedConfig.ProxyInfo> batch : batches) {
            all.addAll(batch);
        }
        if (all.size() <= Limits.FAILOVER_TOP_N) {
            return batches;
        }
        final List<SharedConfig.ProxyInfo> few = new ArrayList<>();
        for (int i = 0; i < Limits.FAILOVER_TOP_N; i++) {
            few.add(all.get(nextCandidate++ % all.size()));
        }
        return new ArrayList<>(Collections.singletonList(few));
    }

    /**
     * Not known to be no better than a proxy whose connection breaks off, or dead. One that Telegram's connection kept dropping
     * through may be better: the network may have been to blame.
     */
    private static boolean mayLast(SharedConfig.ProxyInfo info) {
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        return !scheduler.breaksOff(info) && !scheduler.failedLately(info, DEAD_MS);
    }

    private static boolean someoneMayLast() {
        for (List<SharedConfig.ProxyInfo> batch : ProxyListsController.failoverBatches()) {
            for (SharedConfig.ProxyInfo info : batch) {
                if (mayLast(info)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The proxy in use has failed its check in this round: whoever works is better, for as long as it does. */
    private boolean currentIsDead() {
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        return scheduler.resultCount(roundProxy) > verdictCount && !scheduler.lastResultOk(roundProxy);
    }

    private void startFailoverBatch() {
        batchesStarted = true;
        if (failoverBatch >= failoverBatches.size()) {
            if (unstableRound && ProxyCheckScheduler.getInstance().isPending(roundProxy)) {
                return; // if it is dead, one that is no better than unstable will do
            }
            // A later round asks only a few. Another candidate may have answered meanwhile, the user or a second try (REVIEW R221).
            for (List<SharedConfig.ProxyInfo> batch : ProxyListsController.failoverBatches()) {
                for (SharedConfig.ProxyInfo info : batch) {
                    if (answeredInRound(info) > 0 && isGoodEnough(info)) {
                        failoverBatches.add(new ArrayList<>(Collections.singletonList(info)));
                        switchToAvailable();
                        return;
                    }
                }
            }
            foundNothing();
            return;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        batchStartedAt = SystemClock.elapsedRealtime();
        // Asked by others, a candidate has answered in this round: it is taken, not asked again (REVIEW R224). But while the proxy
        // in use has yet to answer, it is: that shows whether the network works meanwhile.
        if ((unstableRound || breakingRound || !scheduler.isPending(roundProxy)) && someoneAnswered()) {
            switchToAvailable();
            return;
        }
        final Set<SharedConfig.ProxyInfo> there = new HashSet<>(SharedConfig.proxyList);
        int good = 0;
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            if (!there.contains(info)) {
                continue; // removed since the round began, by its list's update
            }
            if (breakingRound) {
                if (mayLast(info)) { // else it is not asked just because the proxy in use could be better
                    scheduler.request(info, CheckQueue.Priority.FAILOVER, true);
                }
                continue;
            }
            // A failure younger than 2 minutes is reused. A good result is not: it is from before the drop, and where
            // nothing worked any more, auto-switch went from one such proxy to the next every 15 s (REVIEW R193).
            if (scheduler.isPending(info) || scheduler.latestLatency(info, CheckQueue.FRESH_MS) <= 0) {
                scheduler.request(info, CheckQueue.Priority.FAILOVER, false);
            } else if (good++ < ASK_AGAIN) { // the batch is in the order of their latency
                scheduler.request(info, CheckQueue.Priority.FAILOVER, true);
            }
        }
        AndroidUtilities.cancelRunOnUIThread(askOthers);
        if (good > ASK_AGAIN) {
            AndroidUtilities.runOnUIThread(askOthers, ASK_OTHERS_MS);
        }
        switchToAvailable(); // they may all have failed a moment ago
    }

    /**
     * Asks the candidates of this batch whose good result is from before the drop, unless one has answered since.
     * @param silent those asked first have had their time; false: only if they have failed already
     */
    private void askOthers(boolean silent) {
        if (!isCurrentlyChecking || failoverBatch >= failoverBatches.size()) {
            return;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        final List<SharedConfig.ProxyInfo> others = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            final boolean pending = scheduler.isPending(info);
            if (answeredInRound(info) > 0 && !scheduler.isDropping(info) || pending && !silent) {
                return;
            }
            if (!pending && notAskedYet(info) && SharedConfig.proxyList.contains(info)) {
                others.add(info);
            }
        }
        for (SharedConfig.ProxyInfo info : others) {
            scheduler.request(info, CheckQueue.Priority.FAILOVER, true);
        }
    }

    /** Its good result is from before this round, and it could be what the round looks for. */
    private boolean notAskedYet(SharedConfig.ProxyInfo info) {
        return answeredInRound(info) <= 0 && ProxyCheckScheduler.getInstance().latestLatency(info, CheckQueue.FRESH_MS) > 0 && (!breakingRound || mayLast(info));
    }

    /** The candidate's latency, if its latest result is an answer it gave in this round; a later failure rules it out. */
    private long answeredInRound(SharedConfig.ProxyInfo info) {
        return ProxyCheckScheduler.getInstance().latestLatency(info, SystemClock.elapsedRealtime() - roundStartedAt + 1);
    }

    /** Its connection has not broken off in this round's long check, or this round does not ask for that: whoever answers is better than a dead one. */
    private boolean isGoodEnough(SharedConfig.ProxyInfo info) {
        return !unstableRound && !breakingRound || currentIsDead() || heldInRound(info) && !ProxyCheckScheduler.getInstance().isDropping(info);
    }

    private boolean heldInRound(SharedConfig.ProxyInfo info) {
        return ProxyCheckScheduler.getInstance().passedLongCheck(info, SystemClock.elapsedRealtime() - roundStartedAt + 1);
    }

    /**
     * Who drops Telegram's connection, too, and has been seen in this round to be better than the proxy in use all the same: that
     * one breaks off in every long check.
     */
    private boolean isLessBad(SharedConfig.ProxyInfo info) {
        return breakingRound && heldInRound(info) && !ProxyCheckScheduler.getInstance().breaksOff(info);
    }

    /** One whose connection keeps dropping does not count: it is taken only if nobody else answers. */
    private boolean someoneAnswered() {
        if (failoverBatch < failoverBatches.size()) {
            for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
                if (answeredInRound(info) > 0 && !ProxyCheckScheduler.getInstance().isDropping(info) && isGoodEnough(info)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void switchToAvailable() {
        if (!isCurrentlyChecking) {
            return;
        }
        if (!SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()) {
            endRound("auto-switch or proxy turned off");
            return;
        }
        if (SharedConfig.currentProxy != roundProxy) {
            endRound("the proxy was changed");
            return;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        if (someoneAnswered()) {
            scheduler.failoverNeedsNoMore(roundProxy); // no other candidate is started (REVIEW R213)
        }
        final long now = SystemClock.elapsedRealtime();
        final boolean answered = scheduler.resultCount(roundProxy) > verdictCount;
        final boolean failing;
        boolean dead = currentIsDead();
        if (answered) {
            breakingRound = scheduler.lastResultOk(roundProxy) && scheduler.breaksOff(roundProxy);
        }
        if (unstableRound || breakingRound && !scheduler.isPending(roundProxy)) {
            failing = true;
        } else if (answered) {
            failing = !scheduler.lastResultOk(roundProxy);
        } else if (scheduler.isPending(roundProxy)) {
            // Its own answer decides, and it has its time from when its check begins: on a slow link, or behind another WEB proxy's
            // check, it may wait for a place (REVIEW R217: a working proxy was left 12 s after it had been asked for, and 3 s after
            // its check had begun).
            final long running = scheduler.runningFor(roundProxy);
            // A silent one's ends by itself, in time. If it runs for longer it has been answered, and goes on with its questions (R250).
            final long silentUntil = Math.min(verdictWaitMs, CHECK_MS) + END_MS;
            final long most = running > silentUntil ? verdictWaitMs + CheckAnswer.FURTHER_MS : Math.max(verdictWaitMs, silentUntil + 1);
            // Telegram was connected through it a moment ago, after the outage in which it had failed: then its time begins with that drop, once (REVIEW R276).
            final long since = Math.max(askedAt, Math.min(droppedAt, askedAt + verdictWaitMs));
            final long left = Math.max(verdictWaitMs - (now - since), running > 0 ? most - running : 0);
            if (left > 0) {
                AndroidUtilities.cancelRunOnUIThread(verdictDeadline);
                AndroidUtilities.runOnUIThread(verdictDeadline, left);
                if (batchesStarted) {
                    askOthers(false);
                }
                return;
            }
            // No answer, and no end of its check in time, or it has not even begun: that is no silence, only the connection tells.
            failing = !connected();
            dead = failing && askedAt >= roundStartedAt; // else this round has not asked it at all: it works, and breaks off, and its check is one of a screen's
        } else {
            failing = false; // no answer at all (the check could not run): nothing tells it is down
        }
        if (!failing) {
            endRound("the current proxy answered its check, or gave no answer");
            keptWhileDown();
            return;
        }
        if (!batchesStarted) {
            startFailoverBatch();
            return;
        }
        if (failoverBatch >= failoverBatches.size()) {
            startFailoverBatch(); // they have all had their turn: is there one that will do, after all?
            return;
        }

        final Set<SharedConfig.ProxyInfo> there = new HashSet<>(SharedConfig.proxyList);
        SharedConfig.ProxyInfo best = null;
        long bestPing = Long.MAX_VALUE;
        SharedConfig.ProxyInfo dropping = null; // it answers, and dropped the connection again and again: better than none (R239)
        long droppingPing = Long.MAX_VALUE;
        boolean waiting = false;
        boolean notAsked = false;
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            if (info == null || info == SharedConfig.currentProxy || !there.contains(info)) {
                continue; // the current one, or removed meanwhile (its list was removed)
            }
            if (scheduler.isPending(info)) {
                waiting = true;
                continue;
            }
            final long ms = answeredInRound(info);
            if (ms > 0 && scheduler.isDropping(info)) {
                final boolean breaks = scheduler.breaksOff(info), itBreaks = dropping != null && scheduler.breaksOff(dropping);
                if (dropping == null || breaks == itBreaks && ms < droppingPing || !breaks && itBreaks) {
                    dropping = info;
                    droppingPing = ms;
                }
            } else if (ms > 0 && !isGoodEnough(info)) { // a screen's short check, not one of this round's
                scheduler.request(info, CheckQueue.Priority.FAILOVER, true);
                waiting = true;
            } else if (ms > 0 && ms < bestPing) {
                best = info;
                bestPing = ms;
            } else if (notAskedYet(info)) {
                notAsked = true;
            }
        }
        // From a dead one to the first that works: the search for one that lasts goes on from there (GO_ON_MS).
        if (best == null && dropping != null && (dead || !waiting && !notAsked && !unstableRound && (!breakingRound || isLessBad(dropping)))) {
            best = dropping;
            bestPing = droppingPing;
        }
        if (best == null) {
            final boolean nobody = !waiting || now - batchStartedAt >= ASK_OTHERS_MS;
            if (!waiting && notAsked) {
                askOthers(false);
            } else if (!waiting) {
                failoverBatch++; // every candidate of this batch failed: try the rest
                insertNewOnes();
                startFailoverBatch();
            }
            if (nobody && !breakingRound) { // the current one failed, and nobody takes its place: the lists may bring others (R195)
                ProxyListsController.getInstance().onNothingAnswers(true);
            }
            return;
        }
        // On a very slow link the engine's 10 s are no verdict either (REVIEW R211: on GPRS, where the best of the others took
        // 5.7 s, a proxy that worked was left after one check, in the middle of a Test All).
        final boolean tooSoon = scheduler.runsOnEngine() && 4 * bestPing > CHECK_MS;
        final boolean longAgo = now - roundProxy.availableCheckTime >= OLD_VERDICT_MS;
        // One long check may break off for the network's sake, too.
        if (answered && !unstableRound && !askedAgain && (scheduler.mayHaveFailedInAnOutage(roundProxy) || tooSoon || longAgo || breakingRound)) {
            askedAgain = true;
            // Its second check decides now, and waits for nobody: behind a filter that cuts every connection the first who answers is one that "drops", for
            // which nobody was let go above. In a new list the check stood behind two hundred others, and the dead one stayed in use for minutes (REVIEW R276).
            scheduler.failoverNeedsNoMore(roundProxy);
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(roundProxy.settings), false);
            final long usual = Math.max(bestPing, meta == null ? 0 : meta.lastGoodLatencyMs);
            checkCurrent(Math.min(VERDICT_WAIT_MS, Math.max(SECOND_VERDICT_WAIT_MS, 4 * usual))); // they answer now: if it does too, it is kept (R193)
            return;
        }
        final boolean unstable = unstableRound, breaking = breakingRound, goOn = scheduler.breaksOff(best);
        if (unstable) {
            lastUnstableSwitchAt = now;
            unstableSwitches++;
        }
        endRound("switching to " + ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings)) + " (" + bestPing + " ms)"
                + (breaking ? ", away from a proxy whose connection breaks off" : unstable ? ", away from a proxy that keeps dropping" : ""));
        switchTo(best, bestPing);
        if (goOn) {
            lookAgain(GO_ON_MS);
            keptRecheck = false; // also when it connects: its connection will not last
        }
    }

    /**
     * The round kept the proxy, but it is still not connected: it is looked at again later, waiting twice as long each
     * time (the rotation timeout, then up to a minute); each time counts as trouble (unstable at 3 in 3 minutes).
     */
    private void keptWhileDown() {
        if (lookAgainLater("kept, still not connected") && SystemClock.elapsedRealtime() >= settledAt) {
            noteTrouble();
        }
    }

    private boolean lookAgainLater(String why) {
        if (ApplicationLoader.mainInterfacePaused) {
            return false; // in the background "connecting" is no evidence (tgnet without the engine suspends there)
        }
        if (!SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()) {
            return false;
        }
        final long timeout = ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout) * 1000L;
        keptDelayMs = keptDelayMs == 0 ? timeout : Math.min(KEPT_RECHECK_MAX_MS, keptDelayMs * 2);
        if (!connectingToProxy()) {
            return false; // connected, for a moment at least: arm() waits as long after the next drop
        }
        FileLog.d("proxy lists: " + why + "; looked at again in " + keptDelayMs / 1000 + " s");
        lookAgain(keptDelayMs);
        return true;
    }

    private void noteTrouble() {
        final long now = SystemClock.elapsedRealtime();
        trouble.addLast(now);
        pruneTrouble(now);
        if (trouble.size() >= TROUBLE_LIMIT) {
            ProxyCheckScheduler.getInstance().noteDropping(SharedConfig.currentProxy); // also if nothing leaves it: it is not "the fastest"
        }
    }

    private long unstableGap() {
        return unstableSwitches == 0 ? 0 : Math.min(UNSTABLE_SWITCH_GAP_MAX_MS, UNSTABLE_SWITCH_GAP_MS << Math.min(unstableSwitches - 1, 4));
    }

    private void pruneTrouble(long now) {
        while (!trouble.isEmpty() && now - trouble.peekFirst() > TROUBLE_WINDOW_MS) {
            trouble.removeFirst();
        }
    }

    private void switchTo(SharedConfig.ProxyInfo best, long bestPing) {
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        editor.putBoolean("proxy_enabled", true);
        best.settings.toSharedPreferences(editor);
        editor.apply();

        SharedConfig.currentProxy = best;
        switching = true;
        try {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChangedByRotation);
        } finally {
            switching = false;
        }
        ConnectionsManager.setProxySettings(true, SharedConfig.currentProxy.settings);
        ProxyListsController.switchedBulletin(best, bestPing); // PLAN §3.8: only on a switch the user did not make
    }

    /**
     * R142, round 12: a check showed a proxy clearly faster than the one in use: both are checked again, and it is
     * switched to only if it is still clearly faster ("Switch to the fastest").
     */
    private void maybeSwitchToFaster() {
        if (armed || isCurrentlyChecking || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()
                || !ProxyListsController.isSwitchToFastest()) {
            confirming = null;
            return;
        }
        if (!connected()) {
            return; // a drop is auto-switch's own case, with its timeout
        }
        final long now = SystemClock.elapsedRealtime();
        if (now - lastUserChoiceAt < USER_CHOICE_HOLD_MS || now - lastFasterSwitchAt < FASTER_SWITCH_GAP_MS) {
            confirming = null;
            return;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        final SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        if (confirming != null) {
            if (confirmingAgainst != current || !SharedConfig.proxyList.contains(confirming)) {
                confirming = null;
                return;
            }
            if (scheduler.isPending(confirming) || scheduler.isPending(current)) {
                return; // both answers first
            }
            final SharedConfig.ProxyInfo best = confirming;
            confirming = null;
            final boolean answered = scheduler.resultCount(best) > confirmCountCandidate && scheduler.resultCount(current) > confirmCountCurrent;
            final long bestMs = answered ? scheduler.latestLatency(best, CheckQueue.FRESH_MS) : -1;
            final long currentMs = answered ? scheduler.latestLatency(current, CheckQueue.FRESH_MS) : -1;
            final String tag = ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings));
            if (bestMs > 0 && currentMs > 0 && ProxyListsController.isClearlyFaster(bestMs, currentMs) && !scheduler.isDropping(best)) {
                lastFasterSwitchAt = now;
                FileLog.d("proxy lists: switching to a clearly faster proxy " + tag + " (" + bestMs + " ms against " + currentMs + " ms, checked twice)");
                switchTo(best, bestMs);
            } else {
                fasterRejected.put(ProxyListsStore.identity(best.settings), now);
                FileLog.d("proxy lists: " + tag + " was not clearly faster when checked again (" + bestMs + " ms against " + currentMs + " ms): no switch");
            }
            return;
        }
        if (now - lastConfirmAt < CONFIRM_GAP_MS) {
            return;
        }
        final SharedConfig.ProxyInfo best = ProxyListsController.clearlyFaster(current, fasterRejected, now, FASTER_REJECT_MS);
        if (best == null) {
            return;
        }
        lastConfirmAt = now;
        confirming = best;
        confirmingAgainst = current;
        confirmCountCandidate = scheduler.resultCount(best);
        confirmCountCurrent = scheduler.resultCount(current);
        FileLog.d("proxy lists: " + ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings)) + " looks clearly faster; checking it and the current proxy again");
        scheduler.request(best, CheckQueue.Priority.FAILOVER, true);
        scheduler.request(current, CheckQueue.Priority.FAILOVER, true);
    }

    private void initInternal() {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            NotificationCenter.getInstance(i).addObserver(this, NotificationCenter.didUpdateConnectionState);
        }
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyListsUpdated);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyCheckDone) {
            if (!isCurrentlyChecking) {
                if (keptRecheck && foundNothingAt != NEVER && !nothingWorks()) {
                    somethingAnswers();
                    lookAgain(0); // somebody answers again (the user tests a list): no need to wait for the later look
                }
                maybeSwitchToFaster();
                return;
            }
            switchToAvailable(); // also ends the round if auto-switch or the proxy was turned off meanwhile
        } else if (id == NotificationCenter.proxyListsUpdated) {
            armIfDown(); // there may be somewhere to go now
            lookAtNewOnes();
            if (isCurrentlyChecking && batchesStarted) {
                switchToAvailable(); // it may wait for one that has just been deleted (REVIEW R222)
            }
        } else if (id == NotificationCenter.proxySettingsChanged) {
            if (!switching) {
                lastUserChoiceAt = SystemClock.elapsedRealtime(); // the user's own choice is kept a while (R142)
                ProxyCheckScheduler.getInstance().forgetDropping(SharedConfig.currentProxy);
            }
            AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
            armed = false;
            keptRecheck = false;
            confirming = null;
            trouble.clear(); // the drops counted belong to the proxy before
            keptDelayMs = 0;
            settledAt = SystemClock.elapsedRealtime() + SETTLE_MS; // the new proxy's first reconnects are no drops
            lastState = -1;
            endRound("the proxy was changed"); // the user (or a finished round) chose a proxy: no later switch away from it
            // A proxy chosen while the connection is down gets a timeout of its own: the state may stay "connecting"
            // with no change to report, and without this no round would ever start for it (REVIEW R122).
            if (connectingToProxy()) {
                arm();
            }
        } else if (id == NotificationCenter.didUpdateConnectionState && account == UserConfig.selectedAccount) {
            if (!SharedConfig.isProxyEnabled() && !SharedConfig.proxyRotationEnabled || !somewhereToGo()) {
                return;
            }

            int state = ConnectionsManager.getInstance(account).getConnectionState();
            final boolean wasConnected = lastState == ConnectionsManager.ConnectionStateConnected || lastState == ConnectionsManager.ConnectionStateUpdating;
            final long now = SystemClock.elapsedRealtime();
            if (lastState == ConnectionsManager.ConnectionStateWaitingForNetwork && state != ConnectionsManager.ConnectionStateWaitingForNetwork) {
                settledAt = now + SETTLE_MS; // the network is back: the reconnects that follow are no drops
            }
            if (state == ConnectionsManager.ConnectionStateWaitingForNetwork && !trouble.isEmpty() && now - trouble.peekLast() < NETWORK_LOSS_GAP_MS) {
                trouble.removeLast(); // that drop was the network going away
            }
            lastState = state;
            final boolean isConnected = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
            if (isConnected && !wasConnected) {
                connectedAt = now;
            }
            if (!isConnected && wasConnected) {
                droppedAt = now;
            }
            if (!isConnected && wasConnected && now - connectedAt >= HELD_MS) {
                heldAt = now;
                keptDelayMs = 0;
                if (now - connectedAt >= UNSTABLE_OVER_MS) {
                    unstableSwitches = 0;
                }
            }

            if (state == ConnectionsManager.ConnectionStateConnectingToProxy) {
                if (wasConnected && !ApplicationLoader.mainInterfacePaused && now >= settledAt) {
                    noteTrouble(); // a drop (round 12: three in 3 minutes make the proxy "unstable"); not the background's
                }
                arm();
            } else if (isConnected) {
                if (keptRecheck) {
                    // The kept proxy connected: no later look. (A timeout after a drop keeps running, R112.)
                    AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
                    armed = false;
                    keptRecheck = false;
                }
                switchToAvailable(); // a running round still waits for the current proxy's own check
            } else {
                // No network, or not through a proxy: nothing to judge.
                AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
                armed = false;
                keptRecheck = false;
                endRound("no network or no proxy");
            }
        }
    }
}
