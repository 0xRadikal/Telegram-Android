package org.telegram.utils.network;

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

    private final int account;
    private final PageSize size = new PageSize(100, 3, 1);
    private volatile int session; // another one after a log out, or with another list
    // UI thread: the connection, and how often it was lost.
    private boolean observing, connected;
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
        final int asked = session;
        req.limit = limit;
        final int token = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (asked == session && over.compareAndSet(false, true)) {
                if (response instanceof TLRPC.messages_Dialogs) {
                    final int rows = ((TLRPC.messages_Dialogs) response).dialogs.size();
                    AndroidUtilities.runOnUIThread(() -> size.arrived(rows, path)); // after what the connection has gone through until then
                }
                onComplete.run(response, error);
            }
        });
        final long before = received();
        AndroidUtilities.runOnUIThread(new Runnable() {
            // Not only while connected: where every connection is cut in the middle of the page, nothing else gets through either, and
            // Telegram is "connecting" nearly all the time.
            private long waited;
            private int lostBefore = -1;

            @Override
            public void run() {
                if (asked != session && over.compareAndSet(false, true)) ConnectionsManager.getInstance(account).cancelRequest(token, true);
                if (over.get()) return;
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
        if (connected && !up) { // however short: tgnet's own connection is there again with the first answer
            lost++;
            size.lost();
        }
        connected = up;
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

    /** After a log out, or when the whole list begins anew: nobody wants the pages on their way any more, and nobody hears of them. */
    public void cleanup() {
        session++;
        size.restart();
    }
}
