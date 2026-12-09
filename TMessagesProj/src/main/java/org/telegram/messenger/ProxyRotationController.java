package org.telegram.messenger;

import android.content.SharedPreferences;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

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
    // back to "connected" for a few seconds after each drop. Measured on an emulator: every 16-20 s it dropped and was
    // "connected" again within 4 s, so a timeout that stops on "connected" never ran out and the app stayed on the
    // broken proxy. So the timeout is not stopped by "connected"; when it runs out:
    //   - still not connected and never connected since the drop: the proxy is down; switch to the best candidate;
    //   - connected again meanwhile: the state cannot tell, so the current proxy is checked itself first. If it
    //     answers it works and is kept (stickiness, §5.5: a working proxy is never switched away from); if it fails,
    //     the best candidate is chosen.
    // In the background the state is no evidence either (tgnet without the engine suspends its connections there and
    // reports "connecting"), so there too the current proxy is checked first; a real failure still switches.
    private boolean armed;                // the rotation timeout is running
    private boolean flapped;              // "connected" was reported since the drop
    private boolean isCurrentlyChecking;  // a failover round is running
    private boolean verdictRequested;     // the round asked for a check of the current proxy
    private boolean currentFailed;        // that check failed
    private boolean batchesStarted;
    private SharedConfig.ProxyInfo roundProxy;
    private long roundStartedAt;
    private List<List<SharedConfig.ProxyInfo>> failoverBatches = Collections.emptyList();
    private int failoverBatch;

    // R142, "Switch to the fastest" (under Auto-switch, off unless turned on): while connected, a check that shows a
    // proxy clearly faster than the one in use (ProxyListsController.clearlyFaster) switches to it. Never within 10
    // minutes of the user's own choice, and at most once in 2 minutes.
    private static final long USER_CHOICE_HOLD_MS = 10 * 60_000L;
    private static final long FASTER_SWITCH_GAP_MS = 2 * 60_000L;
    private long lastUserChoiceAt;
    private long lastFasterSwitchAt;
    private boolean switching; // this controller is switching: its own proxySettingsChanged is not the user's choice

    private Runnable checkProxyAndSwitchRunnable = () -> {
        armed = false;
        if (!SharedConfig.isProxyEnabled() || !SharedConfig.proxyRotationEnabled || SharedConfig.currentProxy == null) {
            return;
        }
        isCurrentlyChecking = true;
        roundProxy = SharedConfig.currentProxy;
        roundStartedAt = System.currentTimeMillis();
        verdictRequested = false;
        currentFailed = false;
        batchesStarted = false;
        failoverBatches = ProxyListsController.failoverBatches();
        failoverBatch = 0;
        FileLog.d("proxy lists: auto-switch round (" + (flapped ? "reconnected meanwhile" : "still connecting") + (ApplicationLoader.mainInterfacePaused ? ", in the background" : "") + "), " + failoverBatches.size() + " batches");
        switchToAvailable();
    };

    public static void init() {
        INSTANCE.initInternal();
    }

    private static boolean connectingToProxy() {
        return ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState() == ConnectionsManager.ConnectionStateConnectingToProxy;
    }

    /** Starts the rotation timeout, unless it runs already or a round is on. */
    private void arm() {
        if (isCurrentlyChecking || armed || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()) {
            return;
        }
        armed = true;
        flapped = false;
        final int seconds = ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout);
        FileLog.d("proxy lists: connection to the proxy dropped; auto-switch after " + seconds + " s");
        AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, seconds * 1000L);
    }

    private void endRound(String why) {
        if (isCurrentlyChecking) {
            FileLog.d("proxy lists: auto-switch round ended: " + why);
        }
        isCurrentlyChecking = false;
        verdictRequested = false;
        currentFailed = false;
        batchesStarted = false;
        flapped = false;
        roundProxy = null;
    }

    private void requestVerdict() {
        verdictRequested = true;
        FileLog.d("proxy lists: auto-switch: checking the current proxy " + ProxyCheckScheduler.tag(ProxyListsStore.identity(roundProxy.settings)));
        ProxyCheckScheduler.getInstance().request(roundProxy, CheckQueue.Priority.FAILOVER, true);
    }

    /** The current proxy's check asked for by this round has answered: failed or not. */
    private void readVerdict() {
        if (!verdictRequested || currentFailed || roundProxy == null || ProxyCheckScheduler.getInstance().isPending(roundProxy)) {
            return;
        }
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(roundProxy.settings), false);
        if (meta != null && meta.lastCheckAt >= roundStartedAt && meta.lastOkAt != meta.lastCheckAt) {
            currentFailed = true;
            FileLog.d("proxy lists: auto-switch: the current proxy failed its check");
        }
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
        final boolean failing = currentFailed || !flapped && !ApplicationLoader.mainInterfacePaused && connectingToProxy();
        if (!failing) {
            if (!verdictRequested) {
                requestVerdict();
                return;
            }
            if (ProxyCheckScheduler.getInstance().isPending(roundProxy)) {
                return; // wait for the current proxy's answer
            }
            endRound("the current proxy answered its check, or gave no answer");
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

        final long now = System.currentTimeMillis();
        SharedConfig.ProxyInfo best = null;
        long bestPing = Long.MAX_VALUE;
        boolean waiting = false;
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            if (info == null || info == SharedConfig.currentProxy || !SharedConfig.proxyList.contains(info)) {
                continue; // the current one, or removed meanwhile (its list was removed)
            }
            if (ProxyCheckScheduler.getInstance().isPending(info)) {
                waiting = true;
                continue;
            }
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
            if (meta == null || !CheckQueue.isFresh(now, meta.lastCheckAt)) {
                continue; // no usable answer for this one (for example the check got none)
            }
            final boolean lastCheckOk = meta.lastOkAt == meta.lastCheckAt && meta.lastGoodLatencyMs >= 0;
            if (lastCheckOk && meta.lastGoodLatencyMs < bestPing) {
                best = info;
                bestPing = meta.lastGoodLatencyMs;
            }
        }
        if (best == null) {
            if (!waiting) {
                failoverBatch++; // every candidate of this batch failed: try the rest
                startFailoverBatch();
            }
            return;
        }

        endRound("switching to " + ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings)) + " (" + bestPing + " ms)");
        switchTo(best, bestPing);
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

    /** R142: a check showed a proxy clearly faster than the one in use, which works: "Switch to the fastest". */
    private void maybeSwitchToFaster() {
        if (armed || isCurrentlyChecking || !SharedConfig.proxyRotationEnabled || !SharedConfig.isProxyEnabled()
                || !ProxyListsController.isSwitchToFastest()) {
            return;
        }
        final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        if (state != ConnectionsManager.ConnectionStateConnected && state != ConnectionsManager.ConnectionStateUpdating) {
            return; // a drop is auto-switch's own case, with its timeout
        }
        final long now = System.currentTimeMillis();
        if (now - lastUserChoiceAt < USER_CHOICE_HOLD_MS || now - lastFasterSwitchAt < FASTER_SWITCH_GAP_MS) {
            return;
        }
        final SharedConfig.ProxyInfo best = ProxyListsController.clearlyFaster(now);
        if (best == null) {
            return;
        }
        lastFasterSwitchAt = now;
        final long ms = ProxyListsController.freshLatency(best, now);
        FileLog.d("proxy lists: switching to a clearly faster proxy " + ProxyCheckScheduler.tag(ProxyListsStore.identity(best.settings)) + " (" + ms + " ms)");
        switchTo(best, ms);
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
            readVerdict();
            switchToAvailable(); // also ends the round if auto-switch or the proxy was turned off meanwhile
        } else if (id == NotificationCenter.proxySettingsChanged) {
            if (!switching) {
                lastUserChoiceAt = System.currentTimeMillis(); // the user's own choice is kept a while (R142)
            }
            AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
            armed = false;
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

            if (state == ConnectionsManager.ConnectionStateConnectingToProxy) {
                arm();
            } else if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                if (armed || isCurrentlyChecking) {
                    flapped = true; // the timeout keeps running: see above
                }
                switchToAvailable(); // a running round now needs the current proxy's own check
            } else {
                // No network, or not through a proxy: nothing to judge.
                AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
                armed = false;
                endRound("no network or no proxy");
            }
        }
    }
}
