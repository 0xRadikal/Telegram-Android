package org.telegram.utils.network;

import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.StatsController;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The pages of the list of chats, through a proxy (REVIEW R236).
 * <p>
 * Where proxies are needed, connections to them may carry only so many kilobytes each. All small answers arrive there, the pinned chats
 * too, and a page of 100 chats never does. So the pages begin small, and grow with what comes through ({@link PageSize}); one that is
 * late is asked for again, smaller. Without a proxy nothing changes.
 */
public final class ChatPages implements NotificationCenter.NotificationCenterDelegate {
    private static final long TICK_MS = 500;
    /** tgnet's engine says "connecting" for some milliseconds at times, and has lost nothing: no reason to call a page late. */
    private static final long BLIP_MS = 100;

    private final int account;
    private final PageSize size = new PageSize(100, 10, 5);
    private volatile int session; // another one after a log out
    // UI thread: the connection, since when it is up or down, and how often it was lost.
    private boolean observing, connected, counted = true;
    private long since;
    private int lost;

    public ChatPages(int account) {
        this.account = account;
    }

    /** Asks for so many chats, or for fewer: when the answer comes, req.limit says how many. */
    public void send(TLRPC.TL_messages_getDialogs req, int count, RequestDelegate onComplete) {
        final SharedConfig.ProxyInfo proxy = SharedConfig.isProxyEnabled() ? SharedConfig.currentProxy : null;
        if (proxy == null) {
            req.limit = count;
            ConnectionsManager.getInstance(account).sendRequest(req, onComplete);
            return;
        }
        final String path = ApplicationLoader.getCurrentNetworkType() + " " + proxy.settings.getAddress() + ":" + proxy.settings.getPort();
        final int limit = size.of(count, path);
        final AtomicBoolean over = new AtomicBoolean();
        req.limit = limit;
        final int token = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (over.compareAndSet(false, true)) {
                if (response instanceof TLRPC.messages_Dialogs) {
                    final int rows = ((TLRPC.messages_Dialogs) response).dialogs.size();
                    AndroidUtilities.runOnUIThread(() -> {
                        look(); // first: it may have come over a new connection
                        size.arrived(rows, path);
                    });
                }
                onComplete.run(response, error);
            }
        });
        final int asked = session;
        final long before = received();
        AndroidUtilities.runOnUIThread(new Runnable() {
            // Not only while connected: where every connection is cut in the middle of the page, nothing else gets through either, and
            // Telegram is "connecting" nearly all the time.
            private long waited;
            private int lostBefore = -1;

            @Override
            public void run() {
                if (over.get() || asked != session) return;
                look();
                if (lostBefore < 0) lostBefore = lost;
                if (ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateWaitingForNetwork) waited += TICK_MS;
                if (!size.isLate(limit, waited, received() - before, lost - lostBefore)) {
                    AndroidUtilities.runOnUIThread(this, TICK_MS);
                } else if (over.compareAndSet(false, true)) {
                    ConnectionsManager.getInstance(account).cancelRequest(token, true);
                    size.late(limit, path);
                    FileLog.d("chat pages: " + limit + " chats did not come, " + size.of(count, path) + " are asked for");
                    send(req, count, onComplete);
                }
            }
        });
    }

    /** At every change of the connection's state, and now and then while a page is waited for. */
    private void look() {
        if (!observing) {
            observing = true;
            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.didUpdateConnectionState);
        }
        final int state = ConnectionsManager.getInstance(account).getConnectionState();
        final boolean up = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
        final long now = SystemClock.elapsedRealtime();
        if (!connected && !counted && now - since >= BLIP_MS) {
            counted = true;
            lost++;
        }
        if (up != connected) {
            connected = counted = up;
            since = now;
            if (!up) {
                size.lost(); // what comes next comes over another connection, however soon: tgnet's own is there again with the first answer
            }
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didUpdateConnectionState) {
            look();
        }
    }

    private long received() {
        final StatsController stats = StatsController.getInstance(account);
        long bytes = 0;
        for (int network : new int[]{StatsController.TYPE_MOBILE, StatsController.TYPE_WIFI, StatsController.TYPE_ROAMING}) {
            bytes += stats.getReceivedBytesCount(network, StatsController.TYPE_TOTAL);
        }
        return bytes;
    }

    /** After a log out: what was asked for is not asked for again. */
    public void cleanup() {
        session++;
    }
}
