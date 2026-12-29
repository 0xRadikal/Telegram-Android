package org.telegram.utils.network;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.AppGlobalConfig;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SharedConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The pages of the list of chats, through a proxy (REVIEW R236, R253).
 * <p>
 * Where proxies are needed, connections to them may carry only so much each. All small answers arrive there, and a page of 100 chats may never:
 * then it is asked for again, smaller ({@link PageSize} knows when). Without a proxy nothing changes.
 */
public final class ChatPages {
    /** While a page is waited for: has a connection been lost? That a page is not wanted any more has to be said before the next one is there. */
    private static final long LOOK_MS = 100;

    private final int account;
    private final PageSize size = new PageSize(100, 10);
    private volatile int session; // another one after a log out, or with another list
    private final List<Waited> waited = new ArrayList<>(); // UI thread
    private final Runnable look = this::look;

    public ChatPages(int account) {
        this.account = account;
    }

    /** A page on its way. */
    private final class Waited {
        final TLRPC.TL_messages_getDialogs req;
        final int count, asked = session;
        final boolean empty;
        final RequestDelegate onComplete;
        final PageSize.Page page;
        final AtomicBoolean over = new AtomicBoolean();
        final int token;

        Waited(TLRPC.TL_messages_getDialogs req, int count, boolean empty, Object path, RequestDelegate onComplete) {
            this.req = req;
            this.count = count;
            this.empty = empty;
            this.onComplete = onComplete;
            page = size.of(count, empty, path);
            req.limit = page.rows;
            token = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                final boolean wanted = over.compareAndSet(false, true) && asked == session;
                AndroidUtilities.runOnUIThread(() -> {
                    waited.remove(this);
                    if (wanted && error == null) {
                        size.arrived(page); // after what the connection has gone through until then
                    }
                });
                if (wanted) {
                    onComplete.run(response, error);
                }
            }, ConnectionsManager.RequestFlagNotHeldBack);
            AndroidUtilities.runOnUIThread(() -> {
                look(); // what has ended before is not this page's
                if (!over.get()) {
                    waited.add(this);
                    AndroidUtilities.cancelRunOnUIThread(look);
                    AndroidUtilities.runOnUIThread(look, LOOK_MS);
                }
            });
        }

        /**
         * Nobody wants it any more. Only when a connection has just been lost: then that is said over the next one. Said into the silence of a dead
         * one, it would not be heard, the engine says it only once, and the server would go on sending the page first for ever.
         */
        void drop() {
            waited.remove(this);
            if (over.compareAndSet(false, true)) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
            }
        }

        void again() {
            if (over.get()) {
                return;
            }
            drop();
            send(req, count, empty, onComplete);
            FileLog.d("chat pages: " + page.rows + " chats do not come, " + req.limit + " are asked for");
        }
    }

    /**
     * Asks for so many chats, or for fewer: when the answer comes, req.limit says how many.
     * @param empty there is no chat in the list yet
     */
    public void send(TLRPC.TL_messages_getDialogs req, int count, boolean empty, RequestDelegate onComplete) {
        final SharedConfig.ProxyInfo proxy = SharedConfig.isProxyEnabled() ? SharedConfig.currentProxy : null;
        if (proxy == null) {
            req.limit = count;
            ConnectionsManager.getInstance(account).sendRequest(req, onComplete);
            return;
        }
        new Waited(req, count, empty, ApplicationLoader.getCurrentNetworkType() + " " + proxy.settings.getAddress() + ":" + proxy.settings.getPort(), onComplete);
    }

    private void look() {
        AndroidUtilities.cancelRunOnUIThread(look);
        final long told = ConnectionsManager.getInstance(account).takeLastConnectionBytes();
        if (told > 0 && !waited.isEmpty()) {
            final long bytes = told & 0xffffffffL, cut = told >>> 32;
            // In the middle of which of them, when the archive is waited for as well? The longest: the others are soon over (REVIEW R269).
            Waited longest = null;
            for (Waited w : waited) {
                if (longest == null || w.page.rows > longest.page.rows) {
                    longest = w;
                }
            }
            size.lost(bytes);
            for (Waited w : new ArrayList<>(waited)) {
                if (w.asked != session) {
                    w.drop();
                } else if (size.lost(w.page, bytes, w == longest ? cut : 0, !AppGlobalConfig.mtprotoEngineAtStart(account))) {
                    w.again();
                }
            }
        }
        if (!waited.isEmpty()) {
            AndroidUtilities.runOnUIThread(look, LOOK_MS);
        }
    }

    /** After a log out, or when the whole list begins anew: nobody hears of the pages that are on their way. */
    public void cleanup() {
        session++;
    }
}
