package org.telegram.messenger;

import android.content.SharedPreferences;
import android.os.SystemClock;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.CheckQueue;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ProxyRotationController implements NotificationCenter.NotificationCenterDelegate {
    private final static ProxyRotationController INSTANCE = new ProxyRotationController();

    public final static int DEFAULT_TIMEOUT_INDEX = 1;
    public final static List<Integer> ROTATION_TIMEOUTS = Arrays.asList(
            5, 10, 15, 30, 60
    );

    // Proxy Lists (SPEC §5.4, §5.5): the candidates are the current proxy's lists, best first (FailoverPlanner);
    // the first 8 are checked, and the rest only if all of them fail. Checks go through ProxyCheckScheduler.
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
    //   - the current proxy is checked, and the candidates 3 s later (their results younger than 2 minutes are reused).
    //     With the engine a dead proxy's check runs its whole 10 s, so theirs are there in time, and a drop the proxy
    //     survives costs one check, not nine (REVIEW R190). Without the engine they are checked at the same time;
    //   - it is kept if it answers (stickiness, §5.5: a working proxy is never switched away from). Still not
    //     connected afterwards, it is looked at again later, waiting twice as long each time (up to a minute);
    //   - it is left for the best candidate that answered only if its own check failed, or gave no answer within
    //     12 s while still not connected. Nothing answers (a dead network): nothing switches;
    //   - a proxy that answers its checks but keeps dropping (3 drops, or kept-while-down rounds, in 3 minutes) is
    //     "unstable": the next round leaves it for a candidate that answered, at most once in 10 minutes.
    // In the background the state is no evidence either (tgnet without the engine suspends its connections there and
    // reports "connecting"); the same rules hold.
    private static final long VERDICT_WAIT_MS = 12_000; // the engine's own check timeout is 10 s
    /**
     * With the engine, the candidates wait this long for the current proxy's own answer (REVIEW R190). All at once, on a
     * slow link, their checks took the room its answer needed: twice in 30 s a proxy that Telegram had just reconnected
     * through "failed" and was left (emulator run 50910221353, a link of 12 kbit/s). It costs nothing: there a failed
     * check always ends at 10 s (459 of 459 in five runs), also when the proxy refuses the connection.
     */
    private static final long HEAD_START_MS = 3_000;
    private static final long TROUBLE_WINDOW_MS = 3 * 60_000L;
    private static final int TROUBLE_LIMIT = 3;
    private static final long UNSTABLE_SWITCH_GAP_MS = 10 * 60_000L;
    private static final long KEPT_RECHECK_MAX_MS = 60_000L;
    /**
     * A drop counts as trouble only after this long since the proxy was chosen or the network came back: those
     * reconnect by themselves (run 49175320708: a proxy change, a 3-second network loss and the reconnect after it
     * were counted as three drops, and a working proxy was left as "unstable").
     */
    private static final long SETTLE_MS = 10_000L;
    /** A drop followed this soon by "no network" was the network going away, not the proxy dropping. */
    private static final long NETWORK_LOSS_GAP_MS = 3_000L;
    private static final long NEVER = Long.MIN_VALUE / 4;

    private boolean armed;                // the rotation timeout (or a later look at a kept proxy) is running
    private boolean isCurrentlyChecking;  // a failover round is running
    private boolean unstableRound;        // this round leaves the current proxy for any candidate that answers
    private boolean batchesStarted;
    private SharedConfig.ProxyInfo roundProxy;
    private long roundStartedAt;          // elapsed
    private long verdictCount;            // the current proxy's result count when the round asked for its check
    private List<List<SharedConfig.ProxyInfo>> failoverBatches = Collections.emptyList();
    private int failoverBatch;
    private final ArrayDeque<Long> trouble = new ArrayDeque<>(); // drops and kept-while-down rounds (elapsed)
    private long lastUnstableSwitchAt = NEVER;
    private long keptDelayMs;             // the wait before a kept proxy that stays down is looked at again
    private boolean keptRecheck;          // the timer that runs is that later look (a connection cancels it)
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

    public static void init() {
        INSTANCE.initInternal();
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
        final int seconds = ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout);
        FileLog.d("proxy lists: connection to the proxy dropped; auto-switch after " + seconds + " s");
        AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, seconds * 1000L);
    }

    private void startRound() {
        armed = false;
        keptRecheck = false;
        if (!SharedConfig.isProxyEnabled() || !SharedConfig.proxyRotationEnabled || SharedConfig.currentProxy == null) {
            return;
        }
        isCurrentlyChecking = true;
        roundProxy = SharedConfig.currentProxy;
        roundStartedAt = SystemClock.elapsedRealtime();
        batchesStarted = false;
        failoverBatches = ProxyListsController.failoverBatches();
        failoverBatch = 0;
        pruneTrouble(roundStartedAt);
        unstableRound = trouble.size() >= TROUBLE_LIMIT && roundStartedAt - lastUnstableSwitchAt >= UNSTABLE_SWITCH_GAP_MS;
        FileLog.d("proxy lists: auto-switch round (" + (connected() ? "reconnected meanwhile" : "still connecting")
                + (ApplicationLoader.mainInterfacePaused ? ", in the background" : "")
                + (unstableRound ? ", unstable: " + trouble.size() + " drops in 3 min" : "") + "), " + failoverBatches.size() + " batches");
        if (failoverBatches.isEmpty()) {
            endRound("no candidates"); // nothing to switch to: nothing to check either
            return;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        verdictCount = scheduler.resultCount(roundProxy);
        FileLog.d("proxy lists: auto-switch: checking the current proxy " + ProxyCheckScheduler.tag(ProxyListsStore.identity(roundProxy.settings)));
        scheduler.request(roundProxy, CheckQueue.Priority.FAILOVER, true);
        AndroidUtilities.runOnUIThread(verdictDeadline, VERDICT_WAIT_MS);
        if (!scheduler.runsOnEngine()) {
            startFailoverBatch(); // its check may fail at once: they must be ready then
        } else {
            AndroidUtilities.runOnUIThread(headStartOver, HEAD_START_MS);
        }
    }

    private void endRound(String why) {
        if (isCurrentlyChecking) {
            FileLog.d("proxy lists: auto-switch round ended: " + why);
        }
        AndroidUtilities.cancelRunOnUIThread(verdictDeadline);
        AndroidUtilities.cancelRunOnUIThread(headStartOver);
        isCurrentlyChecking = false;
        unstableRound = false;
        batchesStarted = false;
        roundProxy = null;
    }

    private void startFailoverBatch() {
        batchesStarted = true;
        if (failoverBatch >= failoverBatches.size()) {
            endRound("no working proxy"); // the next drop starts a new round
            return;
        }
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            ProxyCheckScheduler.getInstance().request(info, CheckQueue.Priority.FAILOVER, false);
        }
        switchToAvailable(); // a result younger than 2 minutes may already be good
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
        final long now = SystemClock.elapsedRealtime();
        final boolean answered = scheduler.resultCount(roundProxy) > verdictCount;
        final boolean failing;
        if (unstableRound) {
            failing = true;
        } else if (answered) {
            failing = !scheduler.lastResultOk(roundProxy);
        } else if (scheduler.isPending(roundProxy)) {
            if (now - roundStartedAt < VERDICT_WAIT_MS) {
                return; // the current proxy's own answer decides
            }
            failing = !connected(); // no answer in 12 s: down only if it is still not connected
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
            endRound("no working proxy");
            return;
        }

        SharedConfig.ProxyInfo best = null;
        long bestPing = Long.MAX_VALUE;
        boolean waiting = false;
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            if (info == null || info == SharedConfig.currentProxy || !SharedConfig.proxyList.contains(info)) {
                continue; // the current one, or removed meanwhile (its list was removed)
            }
            if (scheduler.isPending(info)) {
                waiting = true;
                continue;
            }
            // Its latest result, answered and younger than 2 minutes; a later failure (stored or not) rules it out.
            final long ms = scheduler.latestLatency(info, CheckQueue.FRESH_MS);
            if (ms > 0 && ms < bestPing) {
                best = info;
                bestPing = ms;
            }
        }
        if (best == null) {
            if (!waiting) {
                failoverBatch++; // every candidate of this batch failed: try the rest
                startFailoverBatch();
            }
            return;
        }
        final boolean unstable = unstableRound;
        if (unstable) {
            lastUnstableSwitchAt = now;
        }
        endRound("switching to " + ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings)) + " (" + bestPing + " ms)"
                + (unstable ? ", away from a proxy that keeps dropping" : ""));
        switchTo(best, bestPing);
    }

    /**
     * The round kept the proxy, but it is still not connected: it is looked at again later, waiting twice as long each
     * time (the rotation timeout, then up to a minute); each time counts as trouble (unstable at 3 in 3 minutes).
     */
    private void keptWhileDown() {
        if (ApplicationLoader.mainInterfacePaused) {
            return; // in the background "connecting" is no evidence (tgnet without the engine suspends there)
        }
        if (!connectingToProxy() || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()) {
            return;
        }
        if (SystemClock.elapsedRealtime() >= settledAt) {
            noteTrouble();
        }
        final long timeout = ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout) * 1000L;
        keptDelayMs = keptDelayMs == 0 ? timeout : Math.min(KEPT_RECHECK_MAX_MS, keptDelayMs * 2);
        armed = true;
        keptRecheck = true;
        FileLog.d("proxy lists: kept, still not connected; looked at again in " + keptDelayMs / 1000 + " s");
        AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, keptDelayMs);
    }

    private void noteTrouble() {
        final long now = SystemClock.elapsedRealtime();
        trouble.addLast(now);
        pruneTrouble(now);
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
            if (bestMs > 0 && currentMs > 0 && ProxyListsController.isClearlyFaster(bestMs, currentMs)) {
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
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyCheckDone) {
            if (!isCurrentlyChecking) {
                maybeSwitchToFaster();
                return;
            }
            switchToAvailable(); // also ends the round if auto-switch or the proxy was turned off meanwhile
        } else if (id == NotificationCenter.proxySettingsChanged) {
            if (!switching) {
                lastUserChoiceAt = SystemClock.elapsedRealtime(); // the user's own choice is kept a while (R142)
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
            if (!SharedConfig.isProxyEnabled() && !SharedConfig.proxyRotationEnabled || SharedConfig.proxyList.size() <= 1) {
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

            if (state == ConnectionsManager.ConnectionStateConnectingToProxy) {
                if (wasConnected && !ApplicationLoader.mainInterfacePaused && now >= settledAt) {
                    noteTrouble(); // a drop (round 12: three in 3 minutes make the proxy "unstable"); not the background's
                }
                arm();
            } else if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                keptDelayMs = 0;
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
