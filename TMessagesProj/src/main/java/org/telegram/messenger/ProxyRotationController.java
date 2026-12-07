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

    private boolean isCurrentlyChecking;
    // Proxy Lists (SPEC §5.4, §5.5): the candidates are the current proxy's lists, best first (FailoverPlanner);
    // the first 8 are checked, and the rest only if all of them fail. Checks go through ProxyCheckScheduler.
    private List<List<SharedConfig.ProxyInfo>> failoverBatches = Collections.emptyList();
    private int failoverBatch;

    private Runnable checkProxyAndSwitchRunnable = () -> {
        isCurrentlyChecking = true;
        failoverBatches = ProxyListsController.failoverBatches();
        failoverBatch = 0;
        startFailoverBatch();
    };

    public static void init() {
        INSTANCE.initInternal();
    }

    private void startFailoverBatch() {
        if (failoverBatch >= failoverBatches.size()) {
            isCurrentlyChecking = false; // nothing (more) to try; the next failing period starts a new round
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
        if (!SharedConfig.proxyRotationEnabled || failoverBatch >= failoverBatches.size()) {
            isCurrentlyChecking = false;
            return;
        }
        // Stickiness (§5.5): only while the connection is still failing. If it recovered, nothing is switched.
        if (ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState() != ConnectionsManager.ConnectionStateConnectingToProxy) {
            isCurrentlyChecking = false;
            return;
        }

        final long now = System.currentTimeMillis();
        SharedConfig.ProxyInfo best = null;
        long bestPing = Long.MAX_VALUE;
        boolean waiting = false;
        for (SharedConfig.ProxyInfo info : failoverBatches.get(failoverBatch)) {
            if (info == null || info == SharedConfig.currentProxy) {
                continue;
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

        isCurrentlyChecking = false;
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        editor.putBoolean("proxy_enabled", true);
        best.settings.toSharedPreferences(editor);
        editor.apply();

        SharedConfig.currentProxy = best;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChangedByRotation);
        ConnectionsManager.setProxySettings(true, SharedConfig.currentProxy.settings);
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
            if (!SharedConfig.isProxyEnabled() || !SharedConfig.proxyRotationEnabled || SharedConfig.proxyList.size() <= 1 || !isCurrentlyChecking) {
                return;
            }

            switchToAvailable();
        } else if (id == NotificationCenter.proxySettingsChanged) {
            AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
            isCurrentlyChecking = false; // the user (or a finished round) chose a proxy: no later switch away from it
        } else if (id == NotificationCenter.didUpdateConnectionState && account == UserConfig.selectedAccount) {
            if (!SharedConfig.isProxyEnabled() && !SharedConfig.proxyRotationEnabled || SharedConfig.proxyList.size() <= 1) {
                return;
            }

            int state = ConnectionsManager.getInstance(account).getConnectionState();

            if (state == ConnectionsManager.ConnectionStateConnectingToProxy) {
                if (!isCurrentlyChecking) {
                    AndroidUtilities.runOnUIThread(checkProxyAndSwitchRunnable, ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout) * 1000L);
                }
            } else {
                AndroidUtilities.cancelRunOnUIThread(checkProxyAndSwitchRunnable);
                isCurrentlyChecking = false; // the connection works again (or there is no network): stay
            }
        }
    }
}
