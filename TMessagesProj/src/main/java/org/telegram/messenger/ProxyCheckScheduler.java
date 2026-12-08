package org.telegram.messenger;

import android.os.SystemClock;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyHealth;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Proxy Lists (SPEC §5.4): every proxy check of the proxy screen and of failover goes through here.
 * Failover first, then rows the user sees, then sweeps; at most 4 at once (tgnet runs 4 proxy connections,
 * Defines.h PROXY_CONNECTIONS_COUNT), or 8 with tgnet's MTProto engine, where each check is its own session (REVIEW
 * R118); WEB proxies one at a time; a result younger than 2 minutes is reused. Results set the same ProxyInfo fields as before and are also kept on wall-clock time (R24), so they
 * survive restarts and feed the failover order. UI thread only.
 */
public final class ProxyCheckScheduler {

    /**
     * A check normally answers within seconds (WEB: at most 10 s + 20 s, WebProxyConnectionTester). The native
     * client can, rarely, never answer (ConnectionsManager.cpp checkProxyInternal: no proxy connection and no PFS):
     * after this long the slot is freed without counting a failure, and a late answer is ignored.
     */
    private static final long WATCHDOG_MS = 60_000;
    /** §5.4: at most one automatic full sweep per 10 minutes. */
    private static final long SWEEP_INTERVAL_MS = 10 * 60_000L;
    private static final long SAVE_DELAY_MS = 3_000;

    private static volatile ProxyCheckScheduler instance;

    public static ProxyCheckScheduler getInstance() {
        ProxyCheckScheduler local = instance;
        if (local == null) {
            synchronized (ProxyCheckScheduler.class) {
                local = instance;
                if (local == null) {
                    instance = local = new ProxyCheckScheduler();
                }
            }
        }
        return local;
    }

    private final CheckQueue queue = new CheckQueue(engineMode() ? CheckQueue.MAX_IN_FLIGHT_ENGINE : CheckQueue.MAX_IN_FLIGHT);
    /**
     * Proxies are checked once per identity. Editing can leave two ProxyInfo objects with the same settings; both
     * get the result, as both did before (otherwise one would show "checking" for ever).
     */
    private final Map<String, List<SharedConfig.ProxyInfo>> pending = new HashMap<>();
    private final Map<String, Integer> tokens = new HashMap<>();
    private int nextToken;
    private long lastSweepAt;
    private boolean savePending;
    /**
     * Saves at most 3 s after a result, also while results keep coming (a sweep of 100 proxies takes about a minute:
     * measured 53 s on an emulator), so an app killed during a sweep keeps what was checked before.
     */
    private final Runnable saveRunnable = () -> {
        savePending = false;
        try {
            ProxyListsStore.save();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    };

    private ProxyCheckScheduler() {
        FileLog.d("proxy lists: up to " + queue.maxInFlight() + " checks at once");
    }

    /**
     * Whether the account's network runs on the MTProto engine, read the way ConnectionsManager reads it before
     * native_init. A server change applies after a restart there; if it changed since, the only effect is 4 vs 8.
     */
    private static boolean engineMode() {
        try {
            return AppGlobalConfig.mtprotoEngineAtStart(UserConfig.selectedAccount);
        } catch (Throwable t) {
            FileLog.e(t);
            return false;
        }
    }

    /**
     * Asks for a check of one proxy.
     * @param force the user asked ("Test all"): a fresh result is not reused
     * @return true if it is queued or running, false if a result younger than 2 minutes is reused
     */
    public boolean request(SharedConfig.ProxyInfo info, CheckQueue.Priority priority, boolean force) {
        if (info == null || info.settings == null) {
            return false;
        }
        final String id = ProxyListsStore.identity(info.settings);
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        final long lastCheckAt = meta != null ? meta.lastCheckAt : 0;
        final boolean web = info.settings.getType() == ProxySettings.Type.WEB;
        final boolean queued = queue.request(id, web, priority, System.currentTimeMillis(), lastCheckAt, force);
        if (queued) {
            List<SharedConfig.ProxyInfo> infos = pending.get(id);
            if (infos == null) {
                pending.put(id, infos = new ArrayList<>(1));
            }
            if (!infos.contains(info)) {
                infos.add(info);
            }
            // Shown as "Checking" from the moment it is queued, as the previous code did for every proxy it asked
            // the native client to check (which queues beyond 4 itself).
            info.checking = true;
        }
        pump();
        return queued;
    }

    /** The proxy screen: everything, behind the visible rows, at most once per 10 minutes. */
    public void requestSweep(List<SharedConfig.ProxyInfo> proxies) {
        final long now = System.currentTimeMillis();
        if (lastSweepAt > 0 && now >= lastSweepAt && now - lastSweepAt < SWEEP_INTERVAL_MS) {
            return;
        }
        lastSweepAt = now;
        for (int i = 0; i < proxies.size(); i++) {
            request(proxies.get(i), CheckQueue.Priority.SWEEP, false);
        }
    }

    /** The proxy screen closed: what it asked for and has not started yet is dropped (running checks finish). */
    public void cancelScreenChecks() {
        queue.cancel(CheckQueue.Priority.VISIBLE);
        queue.cancel(CheckQueue.Priority.SWEEP);
        for (Iterator<Map.Entry<String, List<SharedConfig.ProxyInfo>>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, List<SharedConfig.ProxyInfo>> e = it.next();
            if (!queue.isQueued(e.getKey()) && !queue.isRunning(e.getKey())) {
                for (SharedConfig.ProxyInfo info : e.getValue()) {
                    info.checking = false; // dropped before it started
                }
                it.remove();
            }
        }
    }

    /** True when no check is queued or running (the proxy screens re-sort then, R21). */
    public boolean isIdle() {
        return queue.queuedCount() == 0 && queue.runningCount() == 0;
    }

    /** True while the proxy is queued or being checked. */
    public boolean isPending(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return false;
        }
        final String id = ProxyListsStore.identity(info.settings);
        return queue.isQueued(id) || queue.isRunning(id);
    }

    /** A short, stable label of a proxy for the debug log (not its address or secret). */
    static String tag(String id) {
        return Integer.toHexString(id.hashCode());
    }

    private void pump() {
        for (String id : queue.dispatch()) {
            start(id);
        }
    }

    private void start(String id) {
        final List<SharedConfig.ProxyInfo> infos = pending.get(id);
        if (infos == null || infos.isEmpty() || !infos.get(0).settings.isValid()) {
            // checkProxy() returns without ever calling back for invalid settings: never hold a slot for it, and tell
            // whoever waits for it (ProxyRotationController) that there is no answer.
            pending.remove(id);
            queue.finished(id);
            if (infos != null) {
                for (SharedConfig.ProxyInfo info : infos) {
                    info.checking = false;
                }
                for (SharedConfig.ProxyInfo info : infos) {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
                }
            }
            return;
        }
        final int token = ++nextToken;
        tokens.put(id, token);
        for (SharedConfig.ProxyInfo info : infos) {
            info.checking = true;
        }
        FileLog.d("proxy lists: check " + tag(id) + " started (running " + queue.runningCount() + ", queued " + queue.queuedCount() + ")");
        ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(infos.get(0).settings,
                time -> AndroidUtilities.runOnUIThread(() -> onResult(id, token, time)));
        AndroidUtilities.runOnUIThread(() -> onWatchdog(id, token), WATCHDOG_MS);
    }

    private void onResult(String id, int token, long time) {
        final Integer current = tokens.get(id);
        if (current == null || current != token) {
            return; // answered after the watchdog freed the slot
        }
        tokens.remove(id);
        final List<SharedConfig.ProxyInfo> infos = pending.remove(id);
        queue.finished(id);
        FileLog.d("proxy lists: check " + tag(id) + (time == -1 ? " failed" : " ok, " + time + " ms"));
        if (infos != null && !infos.isEmpty()) {
            try {
                // Health first: ProxyRotationController reads it when it hears proxyCheckDone.
                ProxyHealth.applyCheck(ProxyListsStore.meta(id, true), System.currentTimeMillis(), time == -1 ? -1 : time);
                if (!savePending) {
                    savePending = true;
                    AndroidUtilities.runOnUIThread(saveRunnable, SAVE_DELAY_MS);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
            for (SharedConfig.ProxyInfo info : infos) {
                // The same fields the existing check code sets (ProxyListActivity.checkProxyList, ProxyRotationController).
                info.availableCheckTime = SystemClock.elapsedRealtime();
                info.checking = false;
                if (time == -1) {
                    info.available = false;
                    info.ping = 0;
                } else {
                    info.ping = time;
                    info.available = true;
                }
            }
            for (SharedConfig.ProxyInfo info : infos) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
            }
        }
        pump();
    }

    private void onWatchdog(String id, int token) {
        final Integer current = tokens.get(id);
        if (current == null || current != token) {
            return;
        }
        tokens.remove(id);
        final List<SharedConfig.ProxyInfo> infos = pending.remove(id);
        queue.finished(id);
        FileLog.d("proxy lists: no answer to a proxy check within " + WATCHDOG_MS + " ms");
        if (infos != null) {
            for (SharedConfig.ProxyInfo info : infos) {
                info.checking = false; // no result: the previous status stays, and no failure is counted
            }
            for (SharedConfig.ProxyInfo info : infos) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
            }
        }
        pump();
    }
}
