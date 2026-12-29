package org.telegram.messenger;

import android.util.Base64;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyHealth;
import org.telegram.utils.proxy.lists.StateCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Set;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Event simulation of the auto-switch (ProxyRotationController + ProxyCheckScheduler + CheckQueue + ProxyHealth +
 * ProxyListsStore + ProxyListsController.failoverBatches, all real) on behavioral stubs: a fake UI-thread clock,
 * connection-state events and scripted check answers. One scenario per JVM: java SimTest <name>.
 */
public class SimTest {
    static final String SECRET = "dd0123456789abcdef0123456789abcdef";
    static final long REAL0 = System.currentTimeMillis();
    static final Map<String, long[]> NET = new HashMap<>(); // host -> {delay ms (<0: never answers), result ms (-1: fails)}
    static final int C = ConnectionsManager.ConnectionStateConnected, P = ConnectionsManager.ConnectionStateConnectingToProxy,
            N = ConnectionsManager.ConnectionStateWaitingForNetwork;
    static int failures;

    static SharedConfig.ProxyInfo proxy(String host) {
        return proxy(host, true);
    }

    static SharedConfig.ProxyInfo proxy(String host, boolean valid) {
        SharedConfig.ProxyInfo i = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, host, 443, SECRET, valid));
        SharedConfig.proxyList.add(i);
        return i;
    }

    static String id(SharedConfig.ProxyInfo i) {
        return ProxyListsStore.identity(i.settings);
    }

    /** metas: proxy -> {age ms of the last check, latency ms or -1 = that check failed}. Members form one url list. */
    static void seed(List<SharedConfig.ProxyInfo> members, Map<SharedConfig.ProxyInfo, long[]> metas) {
        seed(members, metas, true);
    }

    /** As above; autoSwitch is the list's "Use for auto-switch" (R140). */
    static void seed(List<SharedConfig.ProxyInfo> members, Map<SharedConfig.ProxyInfo, long[]> metas, boolean autoSwitch) {
        ListsState s = new ListsState();
        ListsState.ListInfo my = new ListsState.ListInfo();
        my.id = ListMerger.MY_PROXIES;
        s.lists.add(my);
        ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "L1";
        l.sourceType = "url";
        l.sourceValue = "https://example.com/list.txt";
        l.autoSwitch = autoSwitch;
        s.lists.add(l);
        int pos = 0;
        for (SharedConfig.ProxyInfo i : members) {
            ListsState.Membership m = new ListsState.Membership();
            m.proxyId = id(i);
            m.listId = "L1";
            m.position = pos++;
            s.memberships.add(m);
        }
        for (Map.Entry<SharedConfig.ProxyInfo, long[]> e : metas.entrySet()) {
            ListsState.ProxyMeta p = new ListsState.ProxyMeta();
            p.proxyId = id(e.getKey());
            p.lastCheckAt = REAL0 - e.getValue()[0];
            if (e.getValue()[1] >= 0) {
                p.lastOkAt = p.lastCheckAt;
                p.lastGoodLatencyMs = e.getValue()[1];
            } else {
                p.failStreak = 1;
            }
            s.proxies.put(p.proxyId, p);
        }
        MessagesController.getGlobalMainSettings().edit().putString(ProxyListsStore.KEY, Base64.encodeToString(StateCodec.encode(s), Base64.NO_WRAP)).apply();
    }

    static Map<SharedConfig.ProxyInfo, long[]> metas(Object... kv) {
        Map<SharedConfig.ProxyInfo, long[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 3) {
            m.put((SharedConfig.ProxyInfo) kv[i], new long[]{((Number) kv[i + 1]).longValue(), ((Number) kv[i + 2]).longValue()});
        }
        return m;
    }

    static void net(String host, long delay, long result) {
        NET.put(host, new long[]{delay, result});
    }

    static final Map<String, long[]> SEQ = new HashMap<>(); // host -> results of its checks, in turn
    static final Map<String, Integer> SEQ_I = new HashMap<>();

    /** The host's checks answer these results in turn (after its net() delay, 1.5 s by default). */
    static void seq(String host, long... results) {
        SEQ.put(host, results);
    }

    // ---------------------------------------------------------------- M5: Telegram's side of the curator checks

    static org.telegram.tgnet.TLRPC.Chat chat(long id, String username) {
        org.telegram.tgnet.TLRPC.Chat c = new org.telegram.tgnet.TLRPC.Chat();
        c.id = id;
        c.username = username;
        return c;
    }

    /** A post whose inline button opens a link (as a bot posts a Proxy List card, §12.2). */
    static org.telegram.tgnet.TLRPC.Message postWithButton(String text, String url) {
        org.telegram.tgnet.TLRPC.Message m = new org.telegram.tgnet.TLRPC.Message();
        m.message = text;
        org.telegram.tgnet.TLRPC.TL_replyInlineMarkup markup = new org.telegram.tgnet.TLRPC.TL_replyInlineMarkup();
        org.telegram.tgnet.tl.TL_keyboard.KeyboardInlineButtonRow row = new org.telegram.tgnet.tl.TL_keyboard.KeyboardInlineButtonRow();
        org.telegram.tgnet.tl.TL_keyboard.KeyboardInlineButton b = new org.telegram.tgnet.tl.TL_keyboard.KeyboardInlineButton();
        org.telegram.tgnet.tl.TL_keyboard.TL_inlineButtonTypeUrl type = new org.telegram.tgnet.tl.TL_keyboard.TL_inlineButtonTypeUrl();
        type.url = url;
        b.text = "ADD PROXY LIST";
        b.type = type;
        row.buttons.add(b);
        markup.rows.add(row);
        m.reply_markup = markup;
        return m;
    }

    /**
     * Telegram answers, 0.3 s after each request: the username is this chat (or this peer, or this error); its full
     * info has this description and pinned post id (or this error); the pinned post is this message.
     */
    static void telegram(org.telegram.tgnet.TLRPC.Chat chat, org.telegram.tgnet.TLRPC.Peer peer, org.telegram.tgnet.TLRPC.TL_error resolveError,
                         String about, int pinnedId, org.telegram.tgnet.TLRPC.TL_error fullError, org.telegram.tgnet.TLRPC.Message pinned) {
        ConnectionsManager.api = (req, d) -> AndroidUtilities.runOnUIThread(() -> {
            if (req instanceof org.telegram.tgnet.TLRPC.TL_contacts_resolveUsername) {
                if (resolveError != null) { d.run(null, resolveError); return; }
                org.telegram.tgnet.TLRPC.TL_contacts_resolvedPeer r = new org.telegram.tgnet.TLRPC.TL_contacts_resolvedPeer();
                if (peer != null) {
                    r.peer = peer;
                } else {
                    org.telegram.tgnet.TLRPC.TL_peerChannel p = new org.telegram.tgnet.TLRPC.TL_peerChannel();
                    p.channel_id = chat.id;
                    r.peer = p;
                    r.chats.add(chat);
                }
                d.run(r, null);
            } else if (req instanceof org.telegram.tgnet.TLRPC.TL_channels_getFullChannel) {
                if (fullError != null) { d.run(null, fullError); return; }
                org.telegram.tgnet.TLRPC.TL_messages_chatFull r = new org.telegram.tgnet.TLRPC.TL_messages_chatFull();
                r.full_chat = new org.telegram.tgnet.TLRPC.ChatFull();
                r.full_chat.about = about;
                r.full_chat.pinned_msg_id = pinnedId;
                d.run(r, null);
            } else if (req instanceof org.telegram.tgnet.TLRPC.TL_channels_getMessages) {
                org.telegram.tgnet.TLRPC.messages_Messages r = new org.telegram.tgnet.TLRPC.messages_Messages();
                if (pinned != null) r.messages.add(pinned);
                d.run(r, null);
            }
        }, 300);
    }

    /** The list as it was saved last (not the one in memory). */
    static ListsState.ListInfo savedList(String id) {
        String b64 = MessagesController.getGlobalMainSettings().getString(ProxyListsStore.KEY, null);
        ListsState s = b64 == null ? null : StateCodec.decode(Base64.decode(b64, Base64.DEFAULT));
        return s == null ? null : s.list(id);
    }

    /** A channel the app knows (by id), with these usernames, the first the main one. */
    static org.telegram.tgnet.TLRPC.Chat channel(long id, String title, String... usernames) {
        org.telegram.tgnet.TLRPC.Chat c = chat(id, usernames.length > 0 ? usernames[0] : null);
        c.title = title;
        if (usernames.length > 1) {
            for (String u : usernames) c.usernames.add(new org.telegram.tgnet.TLRPC.TL_username(u, true));
        }
        MessagesController.chats.put(id, c);
        return c;
    }

    static org.telegram.tgnet.TLRPC.Peer peer(String kind, long id) {
        org.telegram.tgnet.TLRPC.Peer p = "channel".equals(kind) ? new org.telegram.tgnet.TLRPC.TL_peerChannel()
                : "user".equals(kind) ? new org.telegram.tgnet.TLRPC.TL_peerUser() : new org.telegram.tgnet.TLRPC.TL_peerChat();
        if ("channel".equals(kind)) p.channel_id = id; else if ("user".equals(kind)) p.user_id = id; else p.chat_id = id;
        return p;
    }

    /** A text message in this chat, its links found as the server finds them (a TL_messageEntityUrl each). */
    static MessageObject textPost(org.telegram.tgnet.TLRPC.Peer in, String text) {
        org.telegram.tgnet.TLRPC.Message m = new org.telegram.tgnet.TLRPC.Message();
        m.message = text;
        m.peer_id = in;
        int i = 0;
        for (String t : text.split(" ", -1)) {
            if (t.contains("t.me/") || t.contains("://")) {
                org.telegram.tgnet.TLRPC.TL_messageEntityUrl e = new org.telegram.tgnet.TLRPC.TL_messageEntityUrl();
                e.offset = i;
                e.length = t.length();
                m.entities.add(e);
            }
            i += t.length() + 1;
        }
        return new MessageObject(m);
    }

    /** A forward of a message from this origin (null: a sender who hides their name). */
    static MessageObject forwarded(MessageObject mo, org.telegram.tgnet.TLRPC.Peer from) {
        mo.messageOwner.fwd_from = new org.telegram.tgnet.TLRPC.MessageFwdHeader();
        mo.messageOwner.fwd_from.from_id = from;
        if (from == null) mo.messageOwner.fwd_from.from_name = "Someone";
        return mo;
    }

    /** A tap on a card for a list the user has: it opens that list (no sheet). */
    static boolean ProxyListCardsOpens(MessageObject post) {
        int sheets = org.telegram.ui.Components.ProxyListAddSheet.opened.size();
        int screens = org.telegram.ui.ActionBar.BaseFragment.presented.size();
        ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), post);
        return org.telegram.ui.Components.ProxyListAddSheet.opened.size() == sheets
                && org.telegram.ui.ActionBar.BaseFragment.presented.size() == screens + 1;
    }

    static String twoProxies(String meta) {
        return meta + "tg://proxy?server=p1.example.com&port=443&secret=dd000000000000000000000000000000a1\n"
                + "tg://proxy?server=p2.example.com&port=443&secret=dd000000000000000000000000000000a2\n";
    }

    /** A list document with proxies on these hosts, in this order, as {@link #proxy} makes them. */
    static String links(String... hosts) {
        final StringBuilder b = new StringBuilder("#profile-title: L1\n");
        for (String h : hosts) b.append("tg://proxy?server=").append(h).append("&port=443&secret=").append(SECRET).append('\n');
        return b.toString();
    }

    /** The hosts of a list's proxies, in its order. */
    static String order(String listId) {
        final StringBuilder b = new StringBuilder();
        for (SharedConfig.ProxyInfo p : ProxyListsController.members(listId)) b.append(b.length() == 0 ? "" : " ").append(p.settings.getAddress());
        return b.toString();
    }

    /** One list "L1" (https://example.com/list.txt) that names this channel; logged in or not. */
    static ListsState.ListInfo curatorList(String channel, boolean loggedIn) {
        SharedConfig.ProxyInfo a = proxy("a");
        seed(Arrays.asList(a), metas());
        start(a, false);
        UserConfig.activated = loggedIn;
        ListsState.ListInfo l = ProxyListsStore.get().list("L1");
        l.providerChannel = channel;
        return l;
    }

    static ListsState.ProxyMeta meta(SharedConfig.ProxyInfo p) {
        return ProxyListsStore.meta(id(p), false);
    }

    static void setState(int s) {
        ConnectionsManager.state = s;
        FileLog.d("== state " + s);
        NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.didUpdateConnectionState);
    }

    static Runnable pendingConnect;

    /** The connection comes up in ms (a later call or a new proxy replaces this). */
    static void reconnectIn(long ms) {
        if (pendingConnect != null) AndroidUtilities.cancelRunOnUIThread(pendingConnect);
        final Runnable r = new Runnable() {
            @Override public void run() {
                if (pendingConnect == this) pendingConnect = null;
                setState(C);
            }
        };
        pendingConnect = r;
        AndroidUtilities.runOnUIThread(r, ms);
    }

    /** Every proxy the app sets takes ms to connect: connecting at once, connected ms later. */
    static void slowConnections(long ms) {
        ConnectionsManager.onSet = () -> AndroidUtilities.runOnUIThread(() -> {
            setState(P);
            reconnectIn(ms);
        });
    }

    /** The checks of the proxies answer as net() and answers() say. */
    static void network() {
        ConnectionsManager.network = new ConnectionsManager.Network() {
            @Override public long delay(ProxySettings s) { long[] b = NET.get(s.getAddress()); return b == null ? 1500 : b[0]; }
            @Override public long result(ProxySettings s) {
                long[] q = SEQ.get(s.getAddress());
                if (q != null) { int i = SEQ_I.merge(s.getAddress(), 1, Integer::sum) - 1; return q[i % q.length]; }
                long[] b = NET.get(s.getAddress()); return b == null ? 300 : b[1]; }
        };
    }

    static void start(SharedConfig.ProxyInfo current, boolean background) {
        network();
        SharedConfig.currentProxy = current;
        SharedConfig.proxyEnabled = true;
        SharedConfig.proxyRotationEnabled = true;
        SharedConfig.proxyRotationTimeout = 1; // 10 s
        ApplicationLoader.mainInterfacePaused = background;
        ConnectionsManager.state = C;
        ProxyListsStore.get();
        ProxyRotationController.init();
    }

    static void state(long atMs, int s) {
        at(atMs);
        ConnectionsManager.state = s;
        FileLog.d("== state " + s);
        NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.didUpdateConnectionState);
    }

    static void at(long simMs) {
        if (simMs > AndroidUtilities.now) {
            AndroidUtilities.advance(simMs - AndroidUtilities.now);
        }
    }

    static void userSelects(long atMs, SharedConfig.ProxyInfo p) {
        at(atMs);
        FileLog.d("== user selects " + p);
        SharedConfig.currentProxy = p;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    static void expect(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    /**
     * The production code times these on the wall clock (System.currentTimeMillis), which the simulator does not move:
     * "time passing" is modelled by making what was remembered that long ago.
     */
    static void ageWallClock(long ms) throws Exception {
        java.lang.reflect.Field inst = ProxyRotationController.class.getDeclaredField("INSTANCE");
        inst.setAccessible(true);
        Object rc = inst.get(null);
        for (String f : new String[]{"lastUserChoiceAt", "lastFasterSwitchAt"}) {
            java.lang.reflect.Field fl = ProxyRotationController.class.getDeclaredField(f);
            fl.setAccessible(true);
            fl.setLong(rc, fl.getLong(rc) - ms);
        }
        java.lang.reflect.Field sweep = ProxyCheckScheduler.class.getDeclaredField("lastSweepAt");
        sweep.setAccessible(true);
        sweep.setLong(ProxyCheckScheduler.getInstance(), sweep.getLong(ProxyCheckScheduler.getInstance()) - ms);
        for (ListsState.ProxyMeta m : ProxyListsStore.get().proxies.values()) {
            if (m.lastCheckAt > 0) m.lastCheckAt -= ms;
            if (m.lastOkAt > 0) m.lastOkAt -= ms;
        }
    }

    /** So many proxies that all worked 20 minutes ago; now none does. The first is in use. */
    static List<SharedConfig.ProxyInfo> blackout(int n) {
        final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
        final Object[] kv = new Object[3 * n];
        for (int i = 0; i < n; i++) {
            all.add(proxy("p" + i));
            kv[3 * i] = all.get(i); kv[3 * i + 1] = 20 * 60_000L; kv[3 * i + 2] = 200L + i;
            net("p" + i, AppGlobalConfig.engine ? 10_000 : 5_000, -1);
            all.get(i).available = true;                 // as the app restores it at its start (ProxyListsStore)
            all.get(i).ping = 200L + i;
        }
        seed(all, metas(kv));
        start(all.get(0), false);
        return all;
    }

    /** The user's last Update was msAgo: its debounce goes by the wall clock, which the simulation does not move. */
    @SuppressWarnings("unchecked")
    static void lastUserUpdate(String listId, long msAgo) {
        try {
            final java.lang.reflect.Field f = ProxyListsController.class.getDeclaredField("lastManualUpdate");
            f.setAccessible(true);
            ((java.util.Map<String, Long>) f.get(ProxyListsController.getInstance())).put(listId, System.currentTimeMillis() - msAgo);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the app tells the user from now on, in order (bulletins). */
    static List<String> bulletins() {
        final List<String> said = new ArrayList<>();
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> said.add(String.valueOf(args[1])), NotificationCenter.showBulletin);
        return said;
    }

    /**
     * A blackout(n) that stays: every proxy of the list is blocked. The list was updated this long ago, and its source now
     * has the first {@code kept} of them and two new ones that work.
     */
    static List<SharedConfig.ProxyInfo> deadList(int n, int kept, long updatedAgoMs) {
        final List<SharedConfig.ProxyInfo> all = blackout(n);
        ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - updatedAgoMs;
        final StringBuilder doc = new StringBuilder("#profile-title: L1\n");
        for (int i = 0; i < kept; i++) doc.append("tg://proxy?server=p").append(i).append("&port=443&secret=").append(SECRET).append('\n');
        SimHttp.serve("https://example.com/list.txt", twoProxies(doc.toString()));
        net("p1.example.com", 500, 300);
        net("p2.example.com", 500, 350);
        ProxyListsController.getInstance().onAppResumed();
        state(0, P);
        return all;
    }

    static void memberOf(String listId, SharedConfig.ProxyInfo info, int position) {
        final ListsState.Membership m = new ListsState.Membership();
        m.proxyId = id(info);
        m.listId = listId;
        m.position = position;
        ProxyListsStore.get().memberships.add(m);
    }

    /** The first one of all lists' proxies, and of its own. */
    static void firstOf(String listId, SharedConfig.ProxyInfo info) {
        memberOf(listId, info, 0);
        final List<ListsState.Membership> all = ProxyListsStore.get().memberships;
        all.add(0, all.remove(all.size() - 1));
        SharedConfig.proxyList.remove(info);
        SharedConfig.proxyList.add(0, info);
    }

    /** One more list, L2: n blocked proxies q0..., and its source, on a host that answers in half a second, has two that work. */
    static ListsState.ListInfo secondDeadList(int n, long updatedAgoMs) {
        final ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "L2";
        l.sourceType = "url";
        l.sourceValue = "https://quick.example.net/two.txt";
        l.autoSwitch = true;
        l.lastUpdatedAt = REAL0 - updatedAgoMs;
        ProxyListsStore.get().lists.add(l);
        for (int i = 0; i < n; i++) {
            final SharedConfig.ProxyInfo q = proxy("q" + i);
            net("q" + i, 10_000, -1);
            q.available = true;
            q.ping = 400L + i;
            q.availableCheckTime = android.os.SystemClock.elapsedRealtime() - 20 * 60_000L;
            memberOf("L2", q, i);
        }
        SimHttp.serve(l.sourceValue, "#profile-title: L2\ntg://proxy?server=q1.example.net&port=443&secret=dd000000000000000000000000000000b1\n"
                + "tg://proxy?server=q2.example.net&port=443&secret=dd000000000000000000000000000000b2\n");
        SimHttp.slowMs.put(l.sourceValue, 500L);
        net("q1.example.net", 500, 300);
        net("q2.example.net", 500, 350);
        return l;
    }

    /** L1's hundred are dead but for the one in use, L2's hundred work; all results are 20 minutes old. Returns L2's. */
    static List<SharedConfig.ProxyInfo> twoLists() {
        blackout(100);
        net("p0", 500, 200);
        ProxyListsStore.get().list("L1").autoUpdate = false;
        secondDeadList(100, 20 * 60_000L).autoUpdate = false;
        for (int i = 0; i < 100; i++) net("q" + i, 500, 300 + i);
        SharedConfig.proxyRotationEnabled = false;
        state(0, C);
        return new ArrayList<>(ProxyListsController.members("L2"));
    }

    /** When (ms) the first {@code rows} of these had their results, and when none of them was being checked any more; 0: never. */
    static long[] doneAfter(List<SharedConfig.ProxyInfo> infos, int rows, long maxMs) {
        final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
        final long[] t = {0, 0};
        for (long now = AndroidUtilities.now + 250; now <= maxMs && t[1] == 0; now += 250) {
            at(now);
            int n = 0;
            for (SharedConfig.ProxyInfo i : infos.subList(0, rows)) if (sch.resultCount(i) > 0) n++;
            if (n == rows && t[0] == 0) t[0] = now;
            if (!sch.isChecking(infos)) t[1] = now;
        }
        return t;
    }

    /** ProxyListActivity in front of the user, whatever its rows are. */
    static final Object SCREEN = new Object();
    static boolean screenOpen;
    static List<SharedConfig.ProxyInfo> rows = new ArrayList<>();
    /** The list whose tab it shows. */
    static String shownList = "L1";

    /** ProxyListActivity: every change of the lists sweeps them all, and its rows are asked for first. */
    static void screen(List<SharedConfig.ProxyInfo> all, int rowsOnScreen) {
        final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> { if (screenOpen) checkProxyList(SharedConfig.proxyList); },
                NotificationCenter.proxyListsUpdated);
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> { if (screenOpen) sch.lookAgain(rows); },
                NotificationCenter.proxyChecksStarted);
        rows = new ArrayList<>(all.subList(0, rowsOnScreen));
        sweep(new ArrayList<>(SharedConfig.proxyList));
        screenResumed();
    }

    /** ProxyListActivity.checkProxyList: whenever its rows may have changed. */
    static void checkProxyList(List<SharedConfig.ProxyInfo> all) {
        ProxyCheckScheduler.getInstance().onListShown(shownList);
        ProxyCheckScheduler.getInstance().requestSweep(new ArrayList<>(all));
    }

    /** onFragmentCreate (the sweep), then onResume. */
    static void sweep(List<SharedConfig.ProxyInfo> all) {
        checkProxyList(all);
        screenOpen = true;
        ProxyCheckScheduler.getInstance().onScreenResumed(SCREEN);
    }

    /** ProxyListActivity.onResume: it opened, what covered it is gone, or the user is back in the app. */
    static void screenResumed() {
        final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
        sch.onScreenResumed(SCREEN);
        for (SharedConfig.ProxyInfo row : rows) sch.request(row, CheckQueue.Priority.VISIBLE, false);
        checkProxyList(SharedConfig.proxyList);
    }

    /** The user goes to another tab. */
    static void tab(String listId, List<SharedConfig.ProxyInfo> itsRows) {
        shownList = listId;
        rowsNow(itsRows);                      // bound while the finger still moves
        checkProxyList(SharedConfig.proxyList); // onItemSelected
    }

    /** Other rows come on screen: the user scrolls, or goes to another tab. */
    static void rowsNow(List<SharedConfig.ProxyInfo> shown) {
        rows = new ArrayList<>(shown);
        for (SharedConfig.ProxyInfo row : rows) ProxyCheckScheduler.getInstance().request(row, CheckQueue.Priority.VISIBLE, false);
    }

    static void screenPaused() {
        ProxyCheckScheduler.getInstance().onScreenPaused(SCREEN);
    }

    static void closeScreen() {
        screenPaused();
        screenOpen = false;
        ProxyCheckScheduler.getInstance().onScreenClosed();
    }

    /**
     * A list of so many proxies that all answered this long ago (p0 200 ms, p1 201 ms...) and still do. The first is in
     * use, chosen with "Connect to the fastest", and connected; Auto-switch is off, as by default.
     */
    static List<SharedConfig.ProxyInfo> working(int n, long ageMs) {
        return working(n, ageMs, true);
    }

    static List<SharedConfig.ProxyInfo> working(int n, long ageMs, boolean engine) {
        return working(n, ageMs, engine, "p");
    }

    /** @param host each has its number behind it */
    static List<SharedConfig.ProxyInfo> working(int n, long ageMs, boolean engine, String host) {
        AppGlobalConfig.engine = engine;
        final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
        final Object[] kv = new Object[3 * n];
        for (int i = 0; i < n; i++) {
            all.add(proxy(host + i));
            kv[3 * i] = all.get(i); kv[3 * i + 1] = ageMs; kv[3 * i + 2] = 200L + i;
            net(host + i, 500, 200L + i);
            all.get(i).available = true;                 // as the app restores it at its start (ProxyListsStore)
            all.get(i).ping = 200L + i;
        }
        seed(all, metas(kv));
        start(all.get(0), true);
        SharedConfig.proxyRotationEnabled = false;
        ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 60_000;
        resume();
        return all;
    }

    /** LaunchActivity.onResume, in this order. */
    static void resume() {
        ProxyListsController.getInstance().onAppResumed();
        ApplicationLoader.mainInterfacePaused = false;
        if (screenOpen) screenResumed();
    }

    /** LaunchActivity.onPause. */
    static void leave() {
        ApplicationLoader.mainInterfacePaused = true;
        screenPaused();
        ProxyListsController.getInstance().onAppPaused();
    }

    /** So many proxies, 3 of 7 of them fake-TLS; {@code dead} of every ten are, and were at the last check. */
    static List<SharedConfig.ProxyInfo> mixedList(int n, int dead, SharedLink link) {
        final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
        final Object[] kv = new Object[3 * n];
        for (int i = 0; i < n; i++) {
            final boolean tls = i % 7 < 3, gone = i % 10 < dead;
            final String host = (tls ? "t" : "g") + i;
            final SharedConfig.ProxyInfo p = tls ? new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, host, 443, "ee" + SECRET.substring(2) + "676f6f676c652e636f6d", true)) : proxy(host);
            if (tls) {
                SharedConfig.proxyList.add(p);
                link.work.put(host, 2_600.0);
            }
            if (gone) link.dead.add(host);
            p.available = !gone;                         // as the app restores it at its start (ProxyListsStore)
            p.ping = gone ? 0 : 200L + i;
            all.add(p);
            kv[3 * i] = p; kv[3 * i + 1] = 20 * 60_000L; kv[3 * i + 2] = gone ? -1 : 200L + i;
        }
        seed(all, metas(kv));
        return all;
    }

    /** {working proxies called Unavailable, seconds until nothing was being checked any more (0: never)} */
    static int[] verdicts(List<SharedConfig.ProxyInfo> all, SharedLink link, long maxMs) {
        final long t0 = AndroidUtilities.now;
        long done = 0;
        for (long t = t0 + 1_000; t <= t0 + maxMs && done == 0; t += 1_000) {
            at(t);
            if (ProxyCheckScheduler.getInstance().isIdle()) done = t - t0;
        }
        int wrong = 0;
        for (SharedConfig.ProxyInfo i : all) if (!link.dead.contains(i.settings.getAddress()) && ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(i), false))) wrong++;
        return new int[] {wrong, (int) (done / 1000)};
    }

    /**
     * The network comes and goes: from and to of each outage. The engine tries again and again for its 10 s, so a check is
     * answered if they leave room for a whole answer (net() says how long that takes, and that a proxy is dead).
     */
    static void tunnels(long... fromTo) {
        ConnectionsManager.network = new ConnectionsManager.Network() {
            private long[] outcome(ProxySettings s) {
                final long now = AndroidUtilities.now, takes = NET.get(s.getAddress())[0], ping = NET.get(s.getAddress())[1];
                for (long from = now; ping >= 0 && from + takes <= now + 10_000; from += 100) {
                    boolean through = true;
                    for (int i = 0; i < fromTo.length; i += 2) if (from + takes > fromTo[i] && from < fromTo[i + 1]) through = false;
                    if (through) return new long[] {from + takes - now, ping};
                }
                return new long[] {10_000, -1};
            }
            @Override public long delay(ProxySettings s) { return outcome(s)[0]; }
            @Override public long result(ProxySettings s) { return outcome(s)[1]; }
        };
    }

    /** What the scheduler still keeps under this name. */
    static int kept(String field) throws Exception {
        final java.lang.reflect.Field f = ProxyCheckScheduler.class.getDeclaredField(field);
        f.setAccessible(true);
        final Object o = f.get(ProxyCheckScheduler.getInstance());
        return o instanceof Map ? ((Map<?, ?>) o).size() : ((java.util.Collection<?>) o).size();
    }

    static void blocked(int from, int to) {
        for (int i = from; i <= to; i++) net("p" + i, AppGlobalConfig.engine ? 10_000 : 5_000, -1); // so long until it gives up
    }

    static SharedConfig.ProxyInfo fastest(List<SharedConfig.ProxyInfo> all) {
        return ProxyCheckScheduler.getInstance().fastestOf(all);
    }

    /** The first moment from now on, within maxMs, that "Connect to the fastest" would lead to another proxy; 0: never. */
    static long untilAnotherIsOffered(List<SharedConfig.ProxyInfo> all, SharedConfig.ProxyInfo than, long maxMs) {
        final long t0 = AndroidUtilities.now;
        for (long t = t0; t <= t0 + maxMs; t += 100) {
            at(t);
            if (fastest(all) != null && fastest(all) != than) return t;
        }
        return 0;
    }

    /** How long from now until another proxy is in use; 0: not within maxMs. */
    static long untilSwitched(SharedConfig.ProxyInfo from, long maxMs) {
        final long t0 = AndroidUtilities.now;
        for (long t = t0 + 500; t <= t0 + maxMs; t += 500) {
            at(t);
            if (SharedConfig.currentProxy != from) return t - t0;
        }
        return 0;
    }

    static long countLog(String needle) {
        return FileLog.lines.stream().filter(l -> l.contains(needle)).count();
    }

    /** When (ms) the first line with this was logged; 0: none. */
    static long firstLog(String needle) {
        for (String l : FileLog.lines) {
            if (l.contains(needle)) return Math.round(Double.parseDouble(l.trim().split(" ")[0]) * 1000);
        }
        return 0;
    }

    static void edit(SharedConfig.ProxyInfo info, String host) {
        edit(info, new ProxySettings(ProxySettings.Type.MTPROTO, host, 443, SECRET, true));
    }

    /** ProxySettingsActivity's Save, for a proxy that is there already. */
    static void edit(SharedConfig.ProxyInfo info, ProxySettings settings) {
        final ProxySettings before = info.settings;
        info.settings = settings;
        ProxyListsController.onProxyEdited(info, before);
        SharedConfig.saveProxyList();
        if (SharedConfig.currentProxy == info) ConnectionsManager.setProxySettings(true, settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    /** Made at its first use, on the network that the scenario has set by then. */
    static ProxyCheckScheduler sch() {
        return ProxyCheckScheduler.getInstance();
    }

    static long countChecks(SharedConfig.ProxyInfo p) {
        return ConnectionsManager.checks.stream().filter(h -> h.equals(p.settings.getAddress())).count();
    }

    /** The names of the proxies: each has one address unless the scenario says otherwise. */
    static org.telegram.utils.proxy.SimDns dns;

    public static void main(String[] args) throws Exception {
        final String name = args[0];
        System.out.println("### " + name);
        dns = org.telegram.utils.proxy.SimDns.install();
        // Until round 23 every list was tested by itself; since then it is a choice (R258), and these scenarios are about that one.
        final String mode = System.getenv("SIM_AUTO_TEST");
        MessagesController.getGlobalMainSettings().edit().putInt("proxy_auto_test", mode == null ? ProxyCheckScheduler.AUTO_TEST_ALL_LISTS : Integer.parseInt(mode)).apply();
        if (!SimAuto.run(name) && !networks(name) && !screens(name) && !lists(name) && !changes(name) && !SimNames.run(name) && !SimFilter.run(name)) { // four methods: javac refuses one of this size
            throw new IllegalArgumentException(name);
        }
        System.out.println(failures == 0 ? "OK " + name : "FAILED " + name + " (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** What the user and the lists' updates change while proxies are checked. False: no such scenario here. */
    private static boolean changes(String name) throws Exception {
        switch (name) {
            case "an-old-verdict": { // REVIEW R230: a long list of dead ones; the proxy in use has failed at first, and works again
                final List<SharedConfig.ProxyInfo> all = working(71, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                blocked(0, 69);
                final ListsState.ListInfo other = ProxyListsController.createManualList("Not for auto-switch");
                other.autoSwitch = false;
                final SharedConfig.ProxyInfo x = proxy("x");
                net("x", 500, 300);
                memberOf(other.id, x, 0);
                state(0, C);
                state(60_000, P);
                at(72_000);
                sch().checkNow(x, null);                                  // it answers: the network works, so the failure is the proxy's own
                at(81_000);
                expect(countLog("auto-switch round (") == 1 && !all.get(0).available, "it is silent for 20 s, and fails its check");
                net("p0", 500, 200);
                state(82_000, C);
                while (countChecks(all.get(70)) == 0 && AndroidUtilities.now < 300_000) at(AndroidUtilities.now + 250);
                final long found = AndroidUtilities.now;
                expect(found > 95_000, "the only other one that works has its turn at last (" + found / 1000 + " s)");
                at(found + 10_000);
                expect(SharedConfig.currentProxy == all.get(0) && ConnectionsManager.sets == 0, "the one in use is asked again first, and kept: " + SharedConfig.currentProxy);
                // And if it does not work, it is left as before, a few seconds later.
                blocked(0, 0);
                net("p70", 10_000, -1);
                state(400_000, P);
                at(425_000);
                while (countChecks(all.get(70)) == 1 && AndroidUtilities.now < 700_000) at(AndroidUtilities.now + 250);
                net("p70", 500, 240);
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 900_000) at(AndroidUtilities.now + 250);
                expect(SharedConfig.currentProxy == all.get(70), "one that is dead is left (" + SharedConfig.currentProxy + ", " + AndroidUtilities.now / 1000 + " s)");
                break;
            }
            case "somebody-answers-who-may-not-help": { // REVIEW R221: every candidate is dead; a proxy works, in a list that auto-switch leaves alone
                final List<SharedConfig.ProxyInfo> all = working(4, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                blocked(0, 3);
                final ListsState.ListInfo mine = ProxyListsController.createManualList("Not for auto-switch");
                mine.autoSwitch = false;
                final SharedConfig.ProxyInfo x = proxy("x");
                net("x", 500, 300);
                memberOf(mine.id, x, 0);
                state(0, C);
                state(60_000, P);
                screen(SharedConfig.proxyList, 5);
                at(360_000);
                final long rounds = countLog("auto-switch round ("), checks = ConnectionsManager.checks.size();
                at(660_000);
                final long more = countLog("auto-switch round (") - rounds, asked = ConnectionsManager.checks.size() - checks;
                expect(more >= 4 && more <= 6, "in the next five minutes auto-switch looks once a minute (" + more + " times)");
                expect(asked <= 60, "and few checks run for that (" + asked + ")");
                expect(SharedConfig.currentProxy == all.get(0), "it leaves the other list's proxy alone");
                net("p2", 500, 250);
                sch().checkNow(all.get(2), null);
                at(675_000);
                expect(SharedConfig.currentProxy == all.get(2), "but when one of its own answers, it does not wait for the next look");
                break;
            }
            case "one-answers-while-others-are-asked": { // REVIEW R221: a later round asks eight of thirty; meanwhile another one answers the user
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(30);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                state(0, P);
                while (countLog("a few of the candidates") < 2 && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 250);
                final long from = AndroidUtilities.now;
                at(from + 4_000);
                SharedConfig.ProxyInfo other = null;                      // one that this round does not ask
                for (SharedConfig.ProxyInfo p : all.subList(1, 30)) if (!sch().isPending(p)) other = p;
                net(other.settings.getAddress(), 500, 225);
                sch().checkNow(other, null);
                at(from + 14_000);
                expect(SharedConfig.currentProxy == other, "it is a candidate as well, and takes the place of the dead one when the round ends");
                break;
            }
            case "a-deleted-proxy-is-left-alone": { // REVIEW R222: the user has deleted it: the app must not go on connecting to it
                final List<SharedConfig.ProxyInfo> all = working(30, 20 * 60_000L);
                state(0, C);
                final SharedConfig.ProxyInfo last = all.get(29);
                sch().checkNow(last, null);                                 // the last one to answer: it would be asked whether the network works
                at(2_000);
                blocked(0, 29);
                state(20_000, P);
                expect(ProxyListsController.deleteProxy(last) != null && countChecks(last) == 1, "it has answered, and the user deletes it");
                screen(new ArrayList<>(SharedConfig.proxyList), 8);
                at(21_000);
                final SharedConfig.ProxyInfo queued = all.get(28);
                expect(sch().isPending(queued) && countChecks(queued) == 0, "another one waits for its check");
                ProxyListsController.deleteProxy(queued);
                at(31_500);
                final SharedConfig.ProxyInfo failed = all.get(3);
                expect(countChecks(failed) == 1 && sch().isPending(failed), "and one for its second try");
                rows.remove(failed);
                ProxyListsController.deleteProxy(failed);
                at(400_000);
                expect(countChecks(last) == 1, "the first is not asked any more, not even whether the network works (" + (countChecks(last) - 1) + " times)");
                expect(countChecks(queued) == 0 && countChecks(failed) == 1, "nor are the other two (" + countChecks(queued) + ", " + (countChecks(failed) - 1) + ")");
                expect(ProxyListsStore.meta(id(last), false) == null && ProxyListsStore.meta(id(failed), false) == null, "and nothing is kept about them");
                expect(!last.checking && !queued.checking && !failed.checking, "none of them would say Checking after an Undo");
                break;
            }
            case "a-known-one-shows-the-network": { // REVIEW R222: the app has just started, nothing has answered yet; one proxy did a few minutes ago
                final List<SharedConfig.ProxyInfo> all = working(8, 20 * 60_000L);
                blocked(0, 6);
                for (int i = 0; i < 8; i += 7) meta(all.get(i)).lastCheckAt = meta(all.get(i)).lastOkAt = System.currentTimeMillis() - 5 * 60_000L; // young: not asked again
                state(0, P);
                screen(all, 7);
                at(16_000);
                expect(countLog("does the network work? asking") == 1 && countChecks(all.get(7)) == 1, "at the first look it is asked whether the network works, not the one in use (" + countChecks(all.get(7)) + ")");
                at(60_000);
                expect(all.subList(1, 7).stream().allMatch(p -> !p.available && meta(p).failStreak > 0), "so the others' failures are their own");
                expect(kept("retries") == 0, "and nobody has to go on asking");
                break;
            }
            case "an-edit-while-it-is-checked": { // REVIEW R223: "Checking..." for a wrong port; the user corrects it, and it works
                final List<SharedConfig.ProxyInfo> all = working(8, 20 * 60_000L);
                blocked(2, 7);
                final SharedConfig.ProxyInfo it = all.get(2), dead = all.get(3);
                final List<SharedConfig.ProxyInfo> more = all.subList(4, 8);
                meta(dead).lastOkAt = 0;                                  // the second one was dead at its last check: it has one try only
                meta(dead).failStreak = 1;
                dead.available = false;
                state(0, C);
                screen(all, 8);
                at(3_000);
                final String before = id(it);
                expect(it.checking, "it is being checked");
                net("right", 500, 250);
                net("also", 500, 260);
                it.settings = new ProxySettings(ProxySettings.Type.MTPROTO, "right", 443, SECRET, true); // as ProxySettingsActivity does
                dead.settings = new ProxySettings(ProxySettings.Type.MTPROTO, "also", 443, SECRET, true);
                for (SharedConfig.ProxyInfo p : more) p.settings = new ProxySettings(ProxySettings.Type.MTPROTO, "new-" + p.settings.getAddress(), 443, SECRET, true);
                SharedConfig.saveProxyList();
                for (SharedConfig.ProxyInfo p : more) sch().request(p, CheckQueue.Priority.VISIBLE, false);
                sch().request(dead, CheckQueue.Priority.VISIBLE, false);  // its row may hear of it before the scheduler does
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                expect(dead.checking && more.stream().allMatch(p -> p.checking), "they say Checking from the moment they are asked");
                sch().request(it, CheckQueue.Priority.VISIBLE, false);
                at(3_300);
                expect(it.checking && dead.checking && more.stream().allMatch(p -> p.checking), "with the new settings they are being checked");
                at(4_500);
                expect(dead.available && dead.ping == 260, "the second one works as well");
                expect(it.available && it.ping == 250 && !it.checking, "with the right port it answers");
                at(12_000);
                expect(it.available && it.ping == 250 && !it.checking, "the old one's check ends later: that is not this proxy's result");
                expect(dead.available && dead.ping == 260 && !dead.checking, "nor the second one's");
                at(120_000);
                expect(it.available && countChecks(it) == 1, "nor is anything asked about it again");
                expect(ConnectionsManager.checks.stream().filter(h -> h.equals("p2")).count() == 1 && ProxyListsStore.meta(before, false) == null, "or about the old one");
                break;
            }
            case "an-edited-proxy-stays-what-it-was": { // REVIEW R228: Telegram's form changes a proxy in place; for the lists it is another one then
                final SharedConfig.ProxyInfo cur = proxy("cur"), c = proxy("c"), b = proxy("b"), a = proxy("a"), z = proxy("z");
                seed(Arrays.asList(cur, c, b), metas(cur, 60_000, 100, c, 60_000, 300, b, 60_000, 200, a, 60_000, 150));
                start(cur, false);
                SharedConfig.proxyRotationEnabled = false;
                ProxyListsStore.get().list("L1").autoUpdate = false;
                ProxyListsStore.reconcile();                              // a and z are in no list: they are in My Proxies
                ProxyListsController.saveToMyProxies(Collections.singletonList(b));
                ProxyListsController.rename(a, "Home");
                ProxyListsController.setPinned(a, true);
                ProxyListsController.rename(b, "Work");
                ProxyListsController.setPinned(b, true);
                final String mine = ListMerger.MY_PROXIES;
                final int[] told = {0};
                expect(order(mine).equals("a z b"), "My Proxies: " + order(mine));
                // (1) another port, in effect another host here
                edit(a, "a2");
                expect(order(mine).equals("a2 z b"), "it stays in its place in My Proxies: " + order(mine));
                expect("Home".equals(ProxyListsController.displayName(a, mine)) && ProxyListsController.isPinned(a), "with its name and its pin (" + ProxyListsController.displayName(a, mine) + ")");
                expect(!a.available && a.ping == 0, "but the last result was the old one's");
                // (2) and now it is the same as one that a list has
                edit(a, "c");
                expect(order(mine).equals("c z b"), "also when a list has the same one: " + order(mine));
                expect("Home".equals(ProxyListsController.displayName(a, mine)), "still with its name (" + ProxyListsController.displayName(a, mine) + ")");
                expect(order("L1").equals("cur c b"), "the list has it once, as before: " + order("L1"));
                expect(SharedConfig.proxyList.stream().filter(p -> id(p).equals(id(a))).count() == 1, "and so has the app");
                // (3) one that a list has as well: the list's own stays
                at(AndroidUtilities.now + 100);
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> told[0]++, NotificationCenter.proxyListsUpdated);
                edit(b, "b2");
                at(AndroidUtilities.now + 100);
                expect(told[0] == 1, "the lists' tabs hear of it (" + told[0] + ")");
                expect(ProxyListsController.isPinned(b) && !ProxyListsController.isPinned(ProxyListsController.members("L1").get(2)), "the pin goes with the user's");
                expect(order(mine).equals("c z b2") && "Work".equals(ProxyListsController.displayName(b, mine)), "the user's is the edited one: " + order(mine) + ", " + ProxyListsController.displayName(b, mine));
                expect(order("L1").equals("cur c b"), "the list keeps what its source has: " + order("L1"));
                final SharedConfig.ProxyInfo kept = ProxyListsController.members("L1").get(2);
                expect(kept != b && kept.available && kept.ping == 200 && ProxyListsController.displayName(kept, "L1") == null, "with its last result, and without the user's name");
                expect(b.ping == 0 && a.ping == 300, "the new ones show what is known of them: nothing, and the other one's result");
                // (4) the same as the one in use, which is in no list of the user's
                edit(z, "cur");
                expect(order(mine).equals("c cur b2") && SharedConfig.currentProxy == cur && ProxyListsController.members(mine).get(1) == cur, "one row, and it is the one in use: " + order(mine));
                expect(SharedConfig.proxyList.stream().filter(p -> id(p).equals(id(cur))).count() == 1, "the app has it once");
                // (5) a list of the user's own has the edited one as well
                final ListsState.ListInfo own = ProxyListsController.createManualList("Own");
                ProxyListsController.addToList(Arrays.asList(b, a), own.id);
                edit(b, "b3");
                expect(order(own.id).equals("b3 c") && order(mine).equals("c cur b3"), "in the user's own list, too: " + order(own.id));
                edit(b, "c");
                expect(order(own.id).equals("c") && order(mine).equals("c cur"), "and two that are the same now are one there: " + order(own.id) + " / " + order(mine));
                // (6) kept in a list only because it was pinned: the list has dropped it
                final SharedConfig.ProxyInfo theirs = ProxyListsController.members("L1").get(2);
                ProxyListsController.saveToMyProxies(Collections.singletonList(theirs));
                ProxyListsController.setPinned(theirs, true);
                meta(theirs).removedFromList = true;
                edit(theirs, "b4");
                expect(order("L1").equals("cur c") && order(mine).equals("c cur b4") && ProxyListsController.isPinned(theirs), "then the list has it no more, and the user's own is pinned: " + order("L1") + " / " + order(mine));
                at(1_000);
                expect(ProxyListsStore.get().proxies.keySet().equals(ProxyListsStore.proxiesById().keySet()), "nothing is left of what is gone");
                break;
            }
            case "an-edit-before-undo": { // REVIEW R228: random run 1843613: out of a list, edited in My Proxies, and then Undo
                final SharedConfig.ProxyInfo cur = proxy("cur"), a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(cur, a, b), metas(cur, 60_000, 100, a, 60_000, -1, b, 60_000, 200));
                start(cur, false);
                SharedConfig.proxyRotationEnabled = false;
                ProxyListsStore.get().list("L1").autoUpdate = false;
                ProxyListsController.saveToMyProxies(Collections.singletonList(a));
                final List<ProxyListsController.Deleted> d = ProxyListsController.removeUnavailable("L1");
                expect(d.size() == 1 && order("L1").equals("cur b") && order(ListMerger.MY_PROXIES).equals("a"), "an unavailable one leaves the list, and stays in My Proxies");
                edit(a, "a2");
                ProxyListsController.undoDeletes(d);
                at(1_000);
                expect(order("L1").equals("cur a b") && order(ListMerger.MY_PROXIES).equals("a2"), "Undo gives the list what it had, not the edited one: " + order("L1") + " / " + order(ListMerger.MY_PROXIES));
                expect(new java.util.HashSet<>(SharedConfig.proxyList).size() == 4 && SharedConfig.proxyList.size() == 4, "nobody is there twice (" + SharedConfig.proxyList + ")");
                break;
            }
            case "an-update-before-undo": { // REVIEW R223: a proxy is deleted, another list's update brings it, then Undo
                final SharedConfig.ProxyInfo cur = proxy("cur"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(cur, b, c), metas(cur, 60_000, 100, b, 60_000, 200));
                start(cur, false);
                SharedConfig.proxyRotationEnabled = false;
                ProxyListsStore.get().list("L1").autoUpdate = false;
                final ListsState.ListInfo l2 = secondDeadList(0, 60_000L);
                SimHttp.serve(l2.sourceValue, links("b", "c"));
                ProxyListsController.setPinned(b, true);
                ProxyListsController.rename(b, "Home");
                net("c", 10_000, 700);
                sch().request(c, CheckQueue.Priority.SWEEP, false);
                at(1_000);
                expect(b.available && b.ping == 200 && c.checking, "one shows its last result, the other one is being checked");
                final List<ProxyListsController.Deleted> d = ProxyListsController.deleteProxies(Arrays.asList(b, c));
                ProxyListsController.getInstance().updateList("L2", true);
                at(3_000);
                final SharedConfig.ProxyInfo b2 = ProxyListsStore.proxiesById().get(id(b)), c2 = ProxyListsStore.proxiesById().get(id(c));
                expect(b2 != null && b2 != b && c2 != null && c2 != c, "another list brings both");
                expect(c2.checking && !b2.available, "one as new, the other one is still being checked");
                ProxyListsController.undoDeletes(d);
                expect(b2.available && b2.ping == 200, "Undo: its last result is there");
                expect(ProxyListsController.isPinned(b2) && "Home".equals(ProxyListsController.displayName(b2, "L1")), "and its pin and its name");
                at(11_000);
                expect(c2.available && c2.ping == 700 && !c2.checking, "the other one's check had begun before: its answer shows (" + c2.available + ", " + c2.ping + ")");
                break;
            }
            case "undo-while-the-new-row-waits": { // REVIEW R223: random run 1126884: an update brings it back, its check waits, Undo, and the user leaves
                final List<SharedConfig.ProxyInfo> all = working(12, 60_000L);
                blocked(1, 10);
                final SharedConfig.ProxyInfo b = all.get(11);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                final ListsState.ListInfo l2 = secondDeadList(0, 60_000L);
                SimHttp.serve(l2.sourceValue, links("p11"));
                state(0, C);
                screen(all, 8);
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(b);
                rows.remove(b);
                sch().recheck(all.subList(1, 11), new ArrayList<>());     // every place is taken
                ProxyListsController.getInstance().updateList("L2", true);
                at(1_500);
                final SharedConfig.ProxyInfo b2 = ProxyListsStore.proxiesById().get(id(b));
                expect(b2 != b && b2.checking && countChecks(b2) == 0, "it is back as a new one, and waits for its check");
                ProxyListsController.undoDelete(d);
                closeScreen();
                at(3_000);
                expect(!b2.checking && b2.available && b2.ping == 211, "Undo and out: its last result is there (" + b2.available + ", " + b2.ping + ")");
                break;
            }
            case "its-own-meta-before-undo": { // REVIEW R223: as above, and it has been checked again before Undo
                final SharedConfig.ProxyInfo cur = proxy("cur"), b = proxy("b");
                seed(Arrays.asList(cur, b), metas(cur, 60_000, 100, b, 60_000, 200));
                start(cur, false);
                SharedConfig.proxyRotationEnabled = false;
                ProxyListsStore.get().list("L1").autoUpdate = false;
                final ListsState.ListInfo l2 = secondDeadList(0, 60_000L);
                SimHttp.serve(l2.sourceValue, links("b"));
                ProxyListsController.setPinned(b, true);
                ProxyListsController.rename(b, "Home");
                net("b", 500, 90);
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(b);
                ProxyListsController.getInstance().updateList("L2", true);
                at(1_500);
                final SharedConfig.ProxyInfo b2 = ProxyListsStore.proxiesById().get(id(b));
                sch().checkNow(b2, null);
                at(3_000);
                expect(b2.ping == 90 && meta(b2) != null, "it has a result of its own by now");
                final ProxyListsController.Deleted e = ProxyListsController.deleteProxy(b2); // and once more, with another name in between
                ProxyListsController.undoDelete(e);
                ProxyListsController.undoDelete(d);
                expect(b2.available && b2.ping == 90 && meta(b2).lastGoodLatencyMs == 90, "Undo keeps that");
                expect(ProxyListsController.isPinned(b2) && "Home".equals(ProxyListsController.displayName(b2, "L1")), "and brings its pin and its name back");
                ProxyListsController.rename(b2, "Office");
                ProxyListsController.undoDelete(d);
                expect("Office".equals(ProxyListsController.displayName(b2, "L1")), "but a name that the user has given it since stays");
                break;
            }
            case "asked-once-more-by-itself": { // REVIEW R227: EDGE, as in emulator runs 51548791209 and 51548835831: four fake-TLS proxies need 3 s of it each
                AppGlobalConfig.engine = true;
                final SharedLink edge = new SharedLink(330, 800);
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 64; i++) {
                    if (i % 16 == 9) {
                        all.add(new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, "t" + i, 443, "ee" + SECRET.substring(2) + "676f6f676c652e636f6d", true)));
                        SharedConfig.proxyList.add(all.get(i));
                        edge.work.put("t" + i, 3_000.0);
                    } else {
                        all.add(proxy("g" + i));
                    }
                }
                edge.dead.add("g63");
                seed(all, metas());
                ConnectionsManager.link = edge;
                start(all.get(0), false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, C);
                screen(all, 8);
                sch().recheck(all, rows);
                while (!sch().isIdle() && AndroidUtilities.now < 300_000) at(AndroidUtilities.now + 250);
                final long done = AndroidUtilities.now;
                int bad = 0;
                for (SharedConfig.ProxyInfo p : all.subList(0, 63)) if (!p.available) bad++;
                expect(bad > 0, "next to others, some of them have failed twice (" + bad + ", after " + done / 1000 + " s)");
                expect(all.stream().noneMatch(p -> p.checking), "their rows say so, and nothing more");
                final int[] flips = {0};
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> flips[0]++, NotificationCenter.proxyChecksStarted);
                at(done + 60_000);
                expect(all.subList(0, 63).stream().allMatch(p -> p.available && meta(p).failStreak == 0), "by itself each answers: all that work are Available a moment later");
                expect(!all.get(63).available && meta(all.get(63)).failStreak == 1 && flips[0] == 0, "the dead one is still dead, and no row has said Checking for it");
                expect(countLog("once more, by itself") == bad + 1 && kept("appeals") == 0, "each was asked once (" + countLog("once more, by itself") + ")");
                break;
            }
            case "an-outage-ends-with-the-failure": { // REVIEW R227: the network is back a moment before a proxy fails that was dead, and works again
                final List<SharedConfig.ProxyInfo> all = working(9, 20 * 60_000L);
                meta(all.get(8)).lastOkAt = 0;
                meta(all.get(8)).failStreak = 1;
                all.get(8).available = false;
                for (int i = 0; i < 8; i++) net("p" + i, 500, 200 + i);
                net("p8", 1_000, 900);
                tunnels(60_100, 69_700);
                state(0, C);
                at(60_000);
                screen(all, 8);                                           // the eight on screen ask first; they answer at once
                sch().checkNow(all.get(8), null);
                state(63_000, P);
                state(69_800, C);
                at(70_500);
                expect(!all.get(8).available && meta(all.get(8)).failStreak == 2, "others have answered again when it fails: that counts against it");
                at(80_000);                                               // after the others' second tries
                expect(all.get(8).available && all.get(8).ping == 900 && meta(all.get(8)).failStreak == 0, "but they took long, so it is asked once more, and works");
                break;
            }
            case "a-dead-list-is-asked-no-more-than-before": { // REVIEW R227: a new list, and all of it is blocked
                final List<SharedConfig.ProxyInfo> all = working(41, 20 * 60_000L);
                blocked(1, 40);
                for (SharedConfig.ProxyInfo p : all.subList(1, 41)) {
                    meta(p).lastCheckAt = meta(p).lastOkAt = 0;
                    p.available = false;
                }
                state(0, C);
                screen(all, 8);
                at(200_000);
                expect(sch().isIdle() && all.subList(1, 41).stream().allMatch(p -> meta(p).failStreak == 1), "every one of them has failed twice");
                expect(countLog("once more, by itself") == 8 && kept("appeals") == 0, "eight of them are asked once more, and as nobody answers, no others (" + countLog("once more, by itself") + ")");
                closeScreen();
                ageWallClock(20 * 60_000L);
                sweep(new ArrayList<>(SharedConfig.proxyList));
                screenResumed();
                at(400_000);
                expect(all.subList(1, 41).stream().allMatch(p -> meta(p).failStreak == 2) && countLog("once more, by itself") == 16, "so it is at the next visit (" + countLog("once more, by itself") + ")");
                // And those that have been dead for long are not asked even once more.
                for (SharedConfig.ProxyInfo p : all.subList(1, 41)) meta(p).failStreak = 3;
                closeScreen();
                sweep(new ArrayList<>(SharedConfig.proxyList));
                screenResumed();
                final long before = countLog("once more, by itself");
                sch().recheck(all, rows);
                at(600_000);
                expect(countLog("once more, by itself") == before && all.subList(1, 41).stream().allMatch(p -> meta(p).failStreak == 4), "at the next Test All they are known to be dead");
                break;
            }
            case "those-that-worked-are-asked-first": { // REVIEW R227: random run 2001199: the dead ones had failed before them, eight were asked in vain, and no more
                final List<SharedConfig.ProxyInfo> all = working(7, 20 * 60_000L);
                blocked(1, 6);
                for (SharedConfig.ProxyInfo p : all.subList(1, 4)) {      // dead at their last check
                    meta(p).lastOkAt -= 60 * 60_000L;
                    meta(p).failStreak = 1;
                    p.available = false;
                }
                for (int i = 4; i < 7; i++) meta(all.get(i)).lastOkAt = meta(all.get(i)).lastCheckAt += (i == 6 ? 60_000L : 0); // p6 has worked last
                state(0, C);
                at(60_000);
                sch().onScreenResumed(SCREEN);
                sch().linkIsQuick();                                      // a list has just come at once: eight at a time, whoever is silent
                sch().recheck(all.subList(1, 7), new ArrayList<>());
                at(84_000);                                               // the second tries of the other three have begun, and fail as well
                for (int i = 4; i < 7; i++) net("p" + i, 500, 200 + i);
                at(120_000);
                final StringBuilder order = new StringBuilder();
                for (String l : FileLog.lines) {
                    if (l.contains("once more, by itself")) for (SharedConfig.ProxyInfo p : all) if (l.contains(" " + ProxyCheckScheduler.tag(id(p)) + " ")) order.append(p.settings.getAddress()).append(' ');
                }
                expect(order.toString().startsWith("p6 p") && order.indexOf("p1") > order.indexOf("p4") && order.indexOf("p1") > order.indexOf("p5"), "the one that worked last, the others that did, and then the dead ones: " + order);
                expect(all.subList(4, 7).stream().allMatch(p -> p.available), "and the three answer");
                break;
            }
            case "an-appeal-waits-for-the-next-visit": { // REVIEW R227, R244: the user leaves the screen right after the failures, deletes one, and comes back
                final List<SharedConfig.ProxyInfo> all = working(9, 20 * 60_000L);
                for (SharedConfig.ProxyInfo p : all.subList(5, 8)) {      // dead at their last check, and they work again
                    meta(p).lastOkAt = 0;
                    meta(p).failStreak = 1;
                    p.available = false;
                }
                for (SharedConfig.ProxyInfo p : all) {                    // the others' results are young
                    if (p.available) meta(p).lastCheckAt = meta(p).lastOkAt = System.currentTimeMillis();
                }
                tunnels(60_050, 69_900);                                  // Telegram does not notice
                state(0, C);
                at(60_000);
                screen(all, 8);
                at(70_200);
                expect(all.subList(5, 8).stream().noneMatch(p -> p.available || p.checking), "three were silent together, and say so");
                closeScreen();
                expect(all.subList(5, 8).stream().allMatch(p -> meta(p).failStreak == 2) && kept("appeals") == 3, "that is the verdict, as nobody will ask again (" + kept("appeals") + ")");
                final int asked = ConnectionsManager.checks.size();
                at(90_000);
                expect(ConnectionsManager.checks.size() == asked, "with the screen closed nothing is asked");
                final long before = countChecks(all.get(6));
                rows.remove(all.get(6));
                ProxyListsController.deleteProxy(all.get(6));
                sweep(new ArrayList<>(SharedConfig.proxyList));
                screenResumed();
                at(100_000);
                expect(all.get(5).available && all.get(7).available && meta(all.get(5)).failStreak == 0, "at the next visit they are asked once more, and answer");
                expect(countChecks(all.get(6)) == before && kept("appeals") == 0, "but for the one that the user has deleted meanwhile");
                break;
            }
            case "an-appeal-and-check-now": { // REVIEW R227: the user asks while it runs: what counts is the answer to that
                final List<SharedConfig.ProxyInfo> all = working(9, 20 * 60_000L);
                for (int i = 0; i < 8; i++) net("p" + i, 4_000, 3_900);       // a slow link: answers take long
                blocked(8, 8);
                state(0, C);
                screen(all, 8);
                at(20_000);                                               // its second try has begun
                net("p8", 8_000, 7_900);                                  // the next time it answers, late
                sch().recheck(all.subList(0, 8), new ArrayList<>());
                while (countLog("once more, by itself") == 0 && AndroidUtilities.now < 100_000) at(AndroidUtilities.now + 250);
                final long from = AndroidUtilities.now;
                expect(from < 40_000 && !all.get(8).available, "it has failed twice, and is asked once more");
                at(from + 2_000);
                net("p8", 500, 450);
                final List<Long> told = new ArrayList<>();
                sch().checkNow(all.get(8), told::add);
                at(from + 3_000);
                expect(told.equals(Collections.singletonList(450L)) && all.get(8).available, "Check Now answers: " + told);
                at(from + 20_000);
                expect(all.get(8).available && all.get(8).ping == 450 && meta(all.get(8)).failStreak == 0, "the other question is answered after that, and changes nothing (" + all.get(8).ping + ")");
                break;
            }
            case "deleted-while-it-is-checked": { // REVIEW R222: the checks that run end for nobody
                final List<SharedConfig.ProxyInfo> all = working(5, 20 * 60_000L);
                net("p1", 11_000, -1);
                net("p2", 13_000, 12_900);
                net("p3", 1_000, -1);                                     // waits for its second try, and for a sign of the network
                net("p4", 1_000, -1);                                     // so does this one
                state(0, P);
                net("p0", 10_000, -1);
                screen(all, 5);
                at(5_000);
                final SharedConfig.ProxyInfo silent = all.get(1), answers = all.get(2), failed = all.get(4);
                final List<Long> told = new ArrayList<>();
                sch().checkNow(silent, told::add);
                rows.removeAll(Arrays.asList(silent, answers, failed));
                ProxyListsController.deleteProxies(Arrays.asList(silent, answers, failed));
                expect(kept("answerWaiters") == 0 && kept("checkNowPending") == 0, "three are deleted, and nobody waits for them any more");
                final long looks = countChecks(failed);
                at(12_500);
                expect(countLog("a second try before it counts") == 3 && told.isEmpty(), "one is silent: no second try for it, and no word to the user");
                net("p3", 500, 203);
                at(14_500);
                expect(all.get(3).available, "the other one answers: the network works, so the second try of one that is still there goes");
                expect(countChecks(failed) == looks && looks == 1, "but not that of the third one (" + countChecks(failed) + ")");
                expect(ProxyListsStore.meta(id(silent), false) == null && ProxyListsStore.meta(id(answers), false) == null, "nothing is kept about the two");
                expect(!silent.checking && !answers.checking && answers.ping == 202, "nor would an Undo show anything new");
                break;
            }
            case "deleted-after-a-failure-and-undo": { // REVIEW R223: it has failed without a sign of the network, and that is not stored
                final List<SharedConfig.ProxyInfo> all = working(3, 5 * 60_000L);
                blocked(0, 2);
                state(0, P);
                sch().checkNow(all.get(2), null);
                screen(all, 3);
                at(40_000);
                expect(!all.get(2).available && !all.get(2).checking && meta(all.get(2)).failStreak == 0, "its row says Unavailable, though its last stored result, 5 minutes old, is good");
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(all.get(2));
                at(41_000);
                ProxyListsController.undoDelete(d);
                rows = new ArrayList<>(all);
                for (SharedConfig.ProxyInfo p : rows) sch().request(p, CheckQueue.Priority.VISIBLE, false); // the rows are drawn again
                net("p2", 500, 202);
                net("p1", 500, 201);
                at(110_000);
                expect(all.get(2).available, "deleted and back, it is asked again once the network works");
                break;
            }
            case "an-answer-while-it-is-deleted": { // REVIEW R223: its second try answers between Delete and Undo
                final List<SharedConfig.ProxyInfo> all = working(3, 5 * 60_000L);
                blocked(0, 2);
                state(0, P);
                sch().checkNow(all.get(2), null);
                screen(all, 3);
                at(40_000);
                expect(!all.get(2).available && meta(all.get(2)).failStreak == 0, "its row says Unavailable, and that is not stored");
                net("p2", 3_000, 202);
                sch().checkNow(all.get(2), null);
                at(41_000);
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(all.get(2));
                at(44_000);
                ProxyListsController.undoDelete(d);
                net("p2", 500, 202);
                rows = new ArrayList<>(all);
                for (SharedConfig.ProxyInfo p : rows) sch().request(p, CheckQueue.Priority.VISIBLE, false); // the rows are drawn again
                at(60_000);
                expect(all.get(2).available, "it is asked again, and works");
                break;
            }
            case "every-web-proxy-has-its-look": { // REVIEW R192: one of them at each look; whose turn it is must not depend on how many wait
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    all.add(new SharedConfig.ProxyInfo(new ProxySettings(i % 2 == 0 ? ProxySettings.Type.WEB : ProxySettings.Type.MTPROTO, "x" + i, 443, SECRET, true)));
                    net("x" + i, i % 2 == 0 ? 30_000 : 10_000, -1);
                }
                SharedConfig.proxyList.addAll(all);
                seed(all, metas());
                start(all.get(1), false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 8);
                while (countLog("does the network work?") < 1 && AndroidUtilities.now < 400_000) at(AndroidUtilities.now + 500);
                final long from = AndroidUtilities.now;
                final Map<String, Long> before = new HashMap<>();
                for (SharedConfig.ProxyInfo p : all) before.put(id(p), countChecks(p));
                at(from + 9 * 60_000);
                final StringBuilder asked = new StringBuilder();
                long least = 100, most = 0;
                for (SharedConfig.ProxyInfo p : all) {
                    final long n = countChecks(p) - before.get(id(p));
                    asked.append(' ').append(p.settings.getAddress()).append(':').append(n);
                    if (p.settings.getType() == ProxySettings.Type.WEB) { least = Math.min(least, n); most = Math.max(most, n); }
                }
                expect(least >= 1 && most - least <= 1, "in nine minutes every WEB proxy has had as many looks as the others:" + asked);
                // One of them answers once, and is silent again: it is asked first from now on, but not in every one's place.
                net("x0", 2_000, 1_900);
                while (countLog(" ok, 1900 ms") == 0 && AndroidUtilities.now < 3_000_000) at(AndroidUtilities.now + 500);
                net("x0", 30_000, -1);
                at(AndroidUtilities.now + 5 * 60_000);                    // everybody's second try
                for (SharedConfig.ProxyInfo p : all) before.put(id(p), countChecks(p));
                sch().recheck(all, rows);
                at(AndroidUtilities.now + 15 * 60_000);
                least = 100;
                for (SharedConfig.ProxyInfo p : all) if (p.settings.getType() == ProxySettings.Type.WEB) least = Math.min(least, countChecks(p) - before.get(id(p)));
                expect(countLog(" ok, 1900 ms") >= 1 && least >= 2, "one that has answered last does not take the others' turns (" + least + ")");
                break;
            }
            case "the-proof-is-deleted": { // REVIEW R222: it would be asked whether the link is still quick
                final List<SharedConfig.ProxyInfo> all = working(20, 60_000L);
                state(0, C);
                sch().checkNow(all.get(19), null);                        // quick: the link is proven
                at(1_000);
                final SharedConfig.ProxyInfo proof = all.get(19);
                ProxyListsController.deleteProxy(proof);
                blocked(0, 19);
                sch().recheck(new ArrayList<>(all.subList(1, 9)), new ArrayList<>());
                at(30_000);
                expect(countLog("it is not") == 1 && countChecks(proof) == 1, "several are silent: nobody is asked, and the proof is over (" + countChecks(proof) + ")");
                break;
            }
            case "who-hears-of-an-answer-asks-again": { // REVIEW R224: and drops that at once, as auto-switch did
                final List<SharedConfig.ProxyInfo> all = working(3, 60_000L);
                state(0, C);
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> {
                    if (more[0] != all.get(1)) return;
                    for (int i = 0; i < 20; i++) sch().request(all.get(2), CheckQueue.Priority.FAILOVER, true);
                    net("p1", 5_000, 100);
                    for (int i = 0; i < 12; i++) sch().request(proxy("other" + AndroidUtilities.now + i), CheckQueue.Priority.FAILOVER, true); // no place is left
                    sch().request(all.get(1), CheckQueue.Priority.FAILOVER, true);
                    sch().failoverNeedsNoMore(null);
                }, NotificationCenter.proxyCheckDone);
                final List<Long> told = new ArrayList<>();
                sch().checkNow(all.get(1), told::add);
                at(700);
                expect(told.equals(Collections.singletonList(201L)), "the user is told all the same: " + told);
                expect(!all.get(1).checking, "and the row does not say Checking");
                break;
            }
            case "the-one-in-use-answers-once": { // REVIEW R221: all have failed in an outage; one in the second half of the list works
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(30);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                state(0, P);
                while (countLog("no working proxy") < 1 && AndroidUtilities.now < 100_000) at(AndroidUtilities.now + 250);
                net("p25", 500, 225);                                     // the network is back
                net("p0", 500, 200);
                final long kept = countLog("the current proxy answered its check");
                while (countLog("the current proxy answered its check") == kept && AndroidUtilities.now < 200_000) at(AndroidUtilities.now + 100);
                net("p0", 10_000, -1);                                    // it has answered, and died right after that
                final long from = AndroidUtilities.now;
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 250);
                expect(SharedConfig.currentProxy == all.get(25) && AndroidUtilities.now - from <= 60_000, "its answer shows that the network works: now all are asked again, not eight a minute ("
                        + (AndroidUtilities.now - from) / 1000 + " s)");
                break;
            }
            case "an-appeal-from-one-tunnel-into-the-next": { // REVIEW R227: the network goes away in the middle of it, twice: that is enough
                final List<SharedConfig.ProxyInfo> all = working(4, 20 * 60_000L);
                for (SharedConfig.ProxyInfo p : all.subList(1, 4)) {
                    meta(p).lastOkAt = 0;
                    meta(p).failStreak = 1;
                    p.available = false;
                }
                meta(all.get(0)).lastCheckAt = meta(all.get(0)).lastOkAt = System.currentTimeMillis();
                blocked(1, 3);
                state(0, C);
                at(60_000);
                screen(all, 4);                                           // they fail at 70 s, and it stands at 80 s
                for (int t = 85; t < 700; t += 35) {                      // each question is in the middle when the network goes, 5 s after it has come
                    state(t * 1_000L, N);
                    state(t * 1_000L + 30_000, C);
                }
                int most = 0;
                for (SharedConfig.ProxyInfo p : all.subList(1, 4)) most = Math.max(most, (int) countLog("asking " + Integer.toHexString(id(p).hashCode()) + " once more"));
                expect(most == 2 && kept("appeals") == 0, "twice, and not after every tunnel (" + most + ")");
                break;
            }
            case "a-long-answer-right-after-the-failure": { // REVIEW R227: another one has answered a second before, so it stands at once; then the link shows how slow it is
                final List<SharedConfig.ProxyInfo> all = working(4, 20 * 60_000L);
                meta(all.get(1)).lastOkAt = 0;
                meta(all.get(1)).failStreak = 1;                          // known to fail: one check
                all.get(1).available = false;
                for (SharedConfig.ProxyInfo p : all) if (p.available) meta(p).lastCheckAt = meta(p).lastOkAt = System.currentTimeMillis();
                blocked(1, 1);
                state(0, C);
                at(60_000);
                screen(all, 4);                                           // it fails at 70 s
                net("p2", 9_500, 400);                                    // quick by itself, from 60 s on: its check has waited for its turn
                net("p3", 5_000, 5_000);
                AndroidUtilities.runOnUIThread(() -> sch().checkNow(all.get(0), null), 9_000);   // answers at 69.5 s
                AndroidUtilities.runOnUIThread(() -> sch().checkNow(all.get(3), null), 9_200);   // answers at 74.2 s, after 5 s
                at(70_500);
                expect(meta(all.get(1)).failStreak == 2, "it is stored at once");
                net("p1", 500, 201);
                at(80_000);
                expect(countLog("once more, by itself") == 1 && all.get(1).available, "but the answer after it took five seconds: it is asked once more, and works");
                break;
            }
            case "an-appeal-waits-for-the-network": { // REVIEW R227: three that were dead fail together; the network goes away while the first is asked once more
                final List<SharedConfig.ProxyInfo> all = working(4, 20 * 60_000L);
                for (SharedConfig.ProxyInfo p : all.subList(1, 4)) {
                    meta(p).lastOkAt = 0;
                    meta(p).failStreak = 1;
                    p.available = false;
                }
                meta(all.get(0)).lastCheckAt = meta(all.get(0)).lastOkAt = System.currentTimeMillis();
                tunnels(60_020, 110_000);                                 // Telegram notices it after 25 s: they have failed at 70 s, and it has held for 10 more (R244)
                state(0, C);
                at(60_000);
                screen(all, 4);
                state(85_000, N);
                at(109_000);
                expect(countLog("once more, by itself") == 1 && ConnectionsManager.checks.size() == 4, "one is asked once more, and without a network nobody else (" + countLog("once more, by itself") + ")");
                state(110_500, C);
                at(122_000);
                expect(all.subList(1, 4).stream().allMatch(p -> p.available && meta(p).failStreak == 0), "as soon as there is one they have their turn, the first one as well, and all work");
                expect(countLog("once more, by itself") == 4 && kept("appeals") == 0, "that is all (" + countLog("once more, by itself") + ")");
                // A dead one in the same place is not asked for ever.
                ageWallClock(20 * 60_000L);
                meta(all.get(0)).lastCheckAt = meta(all.get(0)).lastOkAt = System.currentTimeMillis();
                tunnels(132_000, 132_001);
                blocked(1, 3);
                for (SharedConfig.ProxyInfo p : all.subList(1, 4)) meta(p).failStreak = 1;
                final long before = countLog("once more, by itself");
                sch().recheck(all.subList(1, 4), new ArrayList<>());
                for (int t = 137; t < 412; t += 14) {                      // "connected" for seconds, again and again (R112)
                    state(t * 1_000L, P);
                    state(t * 1_000L + 11_500, C);
                }
                expect(countLog("once more, by itself") - before <= 2 * 3 && kept("appeals") == 0, "twice at most (" + (countLog("once more, by itself") - before) + " for three)");
                break;
            }
            case "an-outage-nobody-has-noticed": { // REVIEW R244: random run 345723: both tries fall into it, and Telegram says "connected" until just after
                final List<SharedConfig.ProxyInfo> all = working(3, 60_000L, false);
                state(0, C);
                at(1_000);
                for (int i = 0; i < 3; i++) net("p" + i, 5_000, -1);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                state(16_500, P);
                at(20_000);
                expect(meta(all.get(1)).failStreak == 0, "the second failure is no verdict yet");
                AndroidUtilities.runOnUIThread(() -> { for (int i = 0; i < 3; i++) net("p" + i, 500, 200 + i); }, 20_000);
                state(41_000, C);
                at(60_000);
                expect(all.get(1).available && meta(all.get(1)).failStreak == 0, "the network is back, and it was no dead proxy");
                break;
            }
            case "noticed-and-over-again": { // REVIEW R244: the outage ends 3 s after the failure: "connected" again, but by another connection
                final List<SharedConfig.ProxyInfo> all = working(3, 60_000L, false);
                state(0, C);
                at(1_000);
                for (int i = 0; i < 3; i++) net("p" + i, 5_000, -1);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);  // fails at 6 and at 16 s
                AndroidUtilities.runOnUIThread(() -> { for (int i = 0; i < 3; i++) net("p" + i, 500, 200 + i); }, 18_000);
                state(16_500, P);
                state(19_500, C);
                at(40_000);
                expect(all.get(1).available && meta(all.get(1)).failStreak == 0 && countChecks(all.get(1)) == 3, "it has one more try, and works (" + countChecks(all.get(1)) + " checks)");
                break;
            }
            case "connected-again-just-before-it-failed": { // REVIEW R216, R244: the check had one second of the network, out of five; there is nobody to ask
                final List<SharedConfig.ProxyInfo> all = working(2, 60_000L, false);
                state(0, C);
                at(1_000);
                for (int i = 0; i < 2; i++) net("p" + i, 5_000, -1);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                AndroidUtilities.runOnUIThread(() -> { for (int i = 0; i < 2; i++) net("p" + i, 500, 200 + i); }, 14_000);
                state(12_000, P);                                              // its second try runs since 11 s
                state(15_100, C);
                at(17_000);
                expect(!all.get(1).available && countChecks(all.get(1)) == 2, "it has failed for the second time");
                at(40_000);
                expect(all.get(1).available && meta(all.get(1)).failStreak == 0, "a connection that came in the middle of the check is no witness");
                break;
            }
            case "a-slow-answer-after-an-outage": { // REVIEW R245: it took 4 s, and began half a second after the outage: it says nothing about the time before
                final List<SharedConfig.ProxyInfo> all = working(3, 60_000L);
                blocked(0, 2);
                state(0, P);
                at(1_000);
                meta(all.get(1)).failStreak = 1;                               // known to fail: one check
                meta(all.get(1)).lastOkAt = 0;
                all.get(1).available = false;
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);  // fails at 11 s
                at(13_500);
                net("p1", 500, 201);
                net("p2", 4_000, 4_000);
                ProxyCheckScheduler.getInstance().checkNow(all.get(2), null);  // answers at 17.5 s
                at(18_500);
                expect(meta(all.get(1)).failStreak != 2 && countChecks(all.get(1)) == 2, "it has one more try (" + countChecks(all.get(1)) + " checks)");
                at(30_000);
                expect(all.get(1).available, "and works");
                break;
            }
            case "nobody-else-to-ask": { // REVIEW R244: one proxy besides the one in use, and it dies: then "connected" has to do
                final List<SharedConfig.ProxyInfo> all = working(2, 60_000L);
                state(0, C);
                at(1_000);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null); // it answers: the last one to do so
                at(5_000);
                blocked(1, 1);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                at(31_000);
                expect(meta(all.get(1)).failStreak == 0 && !all.get(1).available && !all.get(1).checking, "two failures: it says Unavailable");
                at(41_000);
                expect(meta(all.get(1)).failStreak == 1, "and Telegram has stayed connected: it is stored");
                expect(ConnectionsManager.checks.equals(Arrays.asList("p1", "p1", "p1")), "nobody has asked it a third time " + ConnectionsManager.checks);
                break;
            }
            case "an-appeal-without-an-end": { // REVIEW R227: the engine never says how the check of one ended (R118)
                final List<SharedConfig.ProxyInfo> all = working(5, 20 * 60_000L, true, "198.51.100."); // the check of a name ends by itself (ProxyHosts)
                for (SharedConfig.ProxyInfo p : all.subList(1, 5)) {
                    meta(p).lastOkAt = 0;
                    meta(p).failStreak = 1;
                    p.available = false;
                }
                meta(all.get(0)).lastCheckAt = meta(all.get(0)).lastOkAt = System.currentTimeMillis();
                for (int i = 1; i < 5; i++) net("198.51.100." + i, 10_000, -1);
                state(0, C);
                screen(all, 5);
                at(20_000);                                               // they failed at 10 s, and Telegram has stayed connected (R244)
                for (int i = 1; i < 5; i++) net("198.51.100." + i, -1, -1);
                at(22_000);
                expect(countLog("once more, by itself") == 1, "the first is asked");
                for (int i = 1; i < 5; i++) net("198.51.100." + i, 500, 200 + i);
                at(90_000);
                closeScreen();
                sweep(new ArrayList<>(SharedConfig.proxyList));
                screenResumed();
                at(100_000);
                expect(countLog("once more, by itself") == 4, "the others have their turn all the same, when somebody looks (" + countLog("once more, by itself") + ")");
                break;
            }
            case "a-web-proxy-takes-long-by-nature": { // REVIEW R227: that says nothing about the link
                final List<SharedConfig.ProxyInfo> all = working(3, 20 * 60_000L);
                final SharedConfig.ProxyInfo web = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w", 443, SECRET, true));
                SharedConfig.proxyList.add(web);
                net("w", 9_000, 5_000);
                blocked(2, 2);
                state(0, C);
                screen(all, 3);
                at(17_000);                                               // the second try of the dead one has begun
                sch().checkNow(web, null);
                at(60_000);
                expect(web.available && !all.get(2).available, "one works, and the other one is dead");
                expect(countLog("once more, by itself") == 0, "there is no reason to doubt that");
                break;
            }
            case "long-answers-without-the-engine": { // REVIEW R227: there a check has 5 s, not 10
                final List<SharedConfig.ProxyInfo> all = working(6, 20 * 60_000L, false);
                for (int i = 0; i < 5; i++) net("p" + i, 2_200, 2_100);
                blocked(5, 5);
                state(0, C);
                screen(all, 6);
                at(12_000);
                sch().checkNow(all.get(0), null);                         // answers 5 s before the other one has failed again
                while (countLog(" failed again") == 0 && AndroidUtilities.now < 60_000) {
                    if (AndroidUtilities.now > 13_000) net("p5", 500, 205);
                    at(AndroidUtilities.now + 50);
                }
                at(AndroidUtilities.now + 15_000);
                expect(all.get(5).available && countLog("once more, by itself") == 1, "two seconds are long for an answer there: the one that failed is asked once more");
                break;
            }
            case "the-last-candidate-is-deleted": { // REVIEW R222: auto-switch's round waits for its answer, and the user deletes it
                final List<SharedConfig.ProxyInfo> all = working(2, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                blocked(0, 1);
                state(0, C);
                state(20_000, P);
                at(41_000);
                expect(countLog("auto-switch round (") == 1 && sch().isPending(all.get(1)), "the proxy in use has failed, the other one has not answered yet");
                ProxyListsController.deleteProxy(all.get(1));
                at(41_100);
                expect(countLog("auto-switch round ended: no working proxy") == 1, "the round is over at once");
                at(60_000);
                final SharedConfig.ProxyInfo fresh = proxy("fresh");
                net("fresh", 500, 250);
                memberOf("L1", fresh, 2);
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyListsUpdated, "L1");
                at(90_000);
                expect(SharedConfig.currentProxy == fresh, "and when there is another one, it is found");
                break;
            }
            case "invalid-ones-hold-nobody-up": { // REVIEW R222: more of them than places, before all others
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 20; i++) all.add(proxy("bad" + i, false));
                for (int i = 0; i < 3; i++) all.add(proxy("p" + i));
                seed(all, metas());
                start(all.get(20), false);
                SharedConfig.proxyRotationEnabled = false;
                sch().recheck(all, new ArrayList<>());
                at(5_000);
                expect(all.subList(20, 23).stream().allMatch(p -> p.available), "the three that can be checked have been");
                expect(all.stream().noneMatch(p -> p.checking) && sch().isIdle(), "and no row says Checking");
                break;
            }
            case "an-answer-that-begins-the-batches": { // REVIEW R224: Check Now's answer comes while auto-switch leaves a proxy that keeps dropping
                final List<SharedConfig.ProxyInfo> all = working(4, 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                for (int i = 1; i <= 2; i++) {
                    state(20_000 + 20_000 * i, P);
                    state(21_000 + 20_000 * i, C);
                }
                at(75_000);
                blocked(0, 0);
                state(80_000, P);
                net("p2", 4_000, 3_900);
                net("p1", 5_000, 201);
                net("p3", 5_000, 203);
                at(88_000);
                final long before = countChecks(all.get(2));
                final List<Long> told = new ArrayList<>();
                sch().checkNow(all.get(2), told::add);
                at(91_900);
                expect(countLog("unstable: 3 drops") == 1 && told.isEmpty(), "auto-switch's round has begun");
                at(92_100);
                expect(told.equals(Collections.singletonList(3_900L)), "Check Now has its answer: " + told);
                expect(SharedConfig.currentProxy == all.get(2) && countChecks(all.get(2)) == before + 1, "and auto-switch takes it, without asking again (" + (countChecks(all.get(2)) - before) + " checks)");
                break;
            }
            case "undo-after-an-update": { // REVIEW R225: deleted, the list's update comes without it, then Undo
                final String url = "https://example.com/list.txt";
                SimHttp.serve(url, links("a", "b", "c", "d"));
                SimHttp.etags.put(url, "v1");
                final SharedConfig.ProxyInfo inUse = proxy("a");
                seed(Collections.singletonList(inUse), metas());
                start(inUse, false);
                final ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                l.lastUpdatedAt = REAL0 - 60_000;
                ProxyListsController.getInstance().updateList("L1", true);
                at(1_000);
                l.lastUpdatedAt -= 1_000;                                 // the wall clock stands still here
                ProxyListsController.undoDelete(ProxyListsController.deleteProxy(ProxyListsController.members("L1").get(1)));
                expect("v1".equals(l.etag), "without an update in between, the next one can be told that nothing has changed");
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(ProxyListsController.members("L1").get(1));
                SimHttp.serve(url, links("a", "c", "d"));
                SimHttp.etags.put(url, "v2");
                lastUserUpdate("L1", 60_000);
                ProxyListsController.getInstance().updateList("L1", true);
                at(2_000);
                ProxyListsController.undoDelete(d);
                expect(ProxyListsStore.membersOf("L1").size() == 4, "Undo puts it back: " + order("L1"));
                lastUserUpdate("L1", 60_000);
                ProxyListsController.getInstance().updateList("L1", true);
                at(3_000);
                expect(order("L1").equals("a c d"), "its source has dropped it meanwhile, and so does the next update: " + order("L1"));
                break;
            }
            default:
                return false;
        }
        return true;
    }

    /** Auto-switch and the checks themselves, on all kinds of networks. False: no such scenario here. */
    static boolean networks(String name) throws Exception {
        switch (name) {
            case "classic-fresh": { // proxy down; candidates checked a minute ago: at the timeout a is checked, then the best
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d");
                seed(Arrays.asList(a, b, c, d), metas(b, 60_000, 300, c, 60_000, 200, d, 60_000, -1));
                net("a", 1_000, -1); // down: its own check fails (round 12: that, not "still connecting", decides)
                net("b", 300, 300);
                net("c", 200, 200);
                start(a, false);
                state(0, P);
                at(9_900);
                expect(SharedConfig.currentProxy == a, "no switch before the 10 s timeout");
                at(10_900);
                expect(SharedConfig.currentProxy == a, "at the timeout a is checked first");
                at(11_100);
                expect(SharedConfig.currentProxy == c, "a failed its check: switched at 11 s to the best one that answered (c, 200 ms)");
                expect(countChecks(a) == 1 && countChecks(b) == 1 && countChecks(c) == 1 && countChecks(d) == 0,
                        "one check each: a, and b and c, whose good results are from before the drop (R193); d's failure is reused");
                expect(ConnectionsManager.sets == 1, "native proxy set once");
                break;
            }
            case "classic-stale": { // proxy down; old results: candidates are checked, the first good answer wins
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), e = proxy("e");
                seed(Arrays.asList(a, b, c, e), metas(b, 300_000, 300, c, 300_000, 200));
                net("a", 1_000, -1);
                net("b", 1500, 300);
                net("c", 10_000, -1);
                net("e", 1000, 250);
                start(a, false);
                state(0, P);
                at(10_900);
                expect(SharedConfig.currentProxy == a, "waiting for answers");
                at(11_100);
                expect(SharedConfig.currentProxy == e, "switched at 11 s to the first good answer (e)");
                state(11_500, C); // e connects (a real device reports it within about a second)
                at(30_000);
                expect(ConnectionsManager.sets == 1, "no second switch when later answers arrive");
                expect(countChecks(e) == 1, "e has just answered all that auto-switch asks, and is connected: its own timeout (R119) finds nothing to ask (R250)");
                break;
            }
            case "flapping-wrong-secret": { // transport connects, then drops: must still switch
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), w = proxy("w");
                seed(Arrays.asList(a, b), metas(a, 60_000, 250, b, 60_000, 200));
                net("w", 800, -1);
                net("b", 200, 200);
                start(w, false);
                state(0, P);
                state(100, C);
                state(5_000, P);
                state(5_100, C);
                at(10_700);
                expect(SharedConfig.currentProxy == w, "verifying the current proxy first");
                at(10_900);
                expect(SharedConfig.currentProxy == b, "switched at 10.8 s after the current proxy failed its check (to b, 200 ms)");
                expect(countChecks(w) == 1 && ConnectionsManager.checks.size() == 3, "one check of the current proxy, and of each candidate");
                break;
            }
            case "flapping-but-works": { // transient drops of a working proxy: keep it
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), w = proxy("w");
                seed(Arrays.asList(a, b), metas(a, 60_000, 250, b, 60_000, 200));
                net("w", 800, 220);
                start(w, false);
                state(0, P);
                state(100, C);
                state(13_000, P);
                state(13_100, C);
                at(40_000);
                expect(SharedConfig.currentProxy == w, "kept the working proxy");
                expect(countChecks(w) == 1, "the round at 10 s asks it; at 23 s it is connected again, and its connection was seen to last 13 s ago (R250)");
                expect(ConnectionsManager.checks.size() == 3, "without the engine the candidates are asked with it (" + ConnectionsManager.checks.size() + ")");
                break;
            }
            case "network-blip": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 250, b, 60_000, 200));
                start(a, false);
                state(0, N);
                state(500, P);
                state(1_500, C);
                at(20_000);
                expect(SharedConfig.currentProxy == a, "kept the working proxy after a network change");
                expect(countChecks(a) == 1 && ConnectionsManager.checks.size() == 2, "one check of the current proxy, and one of the candidate");
                break;
            }
            case "recovers-mid-round": { // classic round, then the connection comes back before candidates answer
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 200));
                net("b", 3_000, 300);
                net("c", 3_000, 200);
                net("a", 800, 150);
                start(a, false);
                state(0, P);
                state(11_000, C);
                at(30_000);
                expect(SharedConfig.currentProxy == a, "kept the proxy that recovered (its own check answered)");
                expect(countChecks(a) == 1, "the current proxy was checked once");
                break;
            }
            case "background-legacy-ok": { // background: 'connecting' is not evidence; the proxy works
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 60_000, 200));
                net("a", 800, 300);
                start(a, true);
                state(0, P);
                at(30_000);
                expect(SharedConfig.currentProxy == a, "background: kept the working proxy");
                expect(countChecks(a) == 1 && ConnectionsManager.checks.size() == 2, "background: one check of the current proxy, and one of the candidate");
                break;
            }
            case "background-legacy-dead": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 60_000, 200));
                net("a", 10_000, -1);
                start(a, true);
                state(0, P);
                at(19_900);
                expect(SharedConfig.currentProxy == a, "background: waiting for the current proxy's check");
                at(20_100);
                expect(SharedConfig.currentProxy == b, "background: switched after the current proxy failed (20 s)");
                break;
            }
            case "user-switches-mid-round": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), x = proxy("x");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 200));
                net("b", 3_000, 300);
                net("c", 3_000, 200);
                net("x", 800, 220);
                start(a, false);
                state(0, P);
                userSelects(11_000, x);
                state(12_000, C); // x connects
                at(30_000);
                expect(SharedConfig.currentProxy == x, "the user's choice stands");
                expect(ConnectionsManager.sets == 0, "no automatic switch");
                break;
            }
            case "rotation-off-mid-round": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 200));
                net("a", 1_000, -1);
                net("b", 3_000, 300);
                net("c", 3_000, 200);
                start(a, false);
                state(0, P);
                at(11_000);
                SharedConfig.proxyRotationEnabled = false;
                at(30_000);
                expect(SharedConfig.currentProxy == a, "no switch after auto-switch was turned off");
                expect(countLog("round ended: auto-switch or proxy turned off") == 1, "the round ended");
                SharedConfig.proxyRotationEnabled = true;
                state(31_000, C);
                state(32_000, P);
                at(45_100);
                expect(SharedConfig.currentProxy == c, "turned on again: the next drop switches (a's check fails at 43 s, c answers at 45 s)");
                break;
            }
            case "no-network-cancels": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 60_000, 200));
                net("a", 500, -1);
                net("b", 200, 200);
                start(a, false);
                state(0, P);
                state(3_000, N);
                at(15_000);
                expect(SharedConfig.currentProxy == a && countLog("auto-switch round (") == 0, "no round while there is no network");
                state(16_000, P);
                at(26_600);
                expect(SharedConfig.currentProxy == b, "network back, proxy down: switched 10 s later, once its check failed");
                break;
            }
            case "second-batch": { // the 8 fastest fail now; the slower rest are tried
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[30];
                for (int i = 0; i < 10; i++) {
                    SharedConfig.ProxyInfo p = proxy("p" + i);
                    all.add(p);
                    kv[3 * i] = p;
                    kv[3 * i + 1] = 300_000L;
                    kv[3 * i + 2] = i < 8 ? 100L + i : 500L + i;
                    net("p" + i, 1_000, i < 8 ? -1 : 300);
                }
                seed(all, metas(kv));
                net("a", 1_000, -1);
                start(a, false);
                state(0, P);
                at(14_100);
                String cur = SharedConfig.currentProxy.settings.getAddress();
                expect(cur.equals("p8") || cur.equals("p9"), "switched to a proxy of the second batch (" + cur + ")");
                long firstEight = 0;
                for (int i = 0; i < 8; i++) firstEight += countChecks(all.get(i + 1));
                expect(firstEight == 8, "all 8 of the first batch were checked");
                break;
            }
            case "all-fail": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 200));
                net("a", 1_000, -1);
                net("b", 1_000, -1);
                net("c", 1_000, -1);
                start(a, false);
                state(0, P);
                at(15_000);
                expect(SharedConfig.currentProxy == a && countLog("round ended: no working proxy") == 1, "no working proxy: stays, round ended");
                net("b", 1_000, 300);
                state(20_000, C);
                state(21_000, P);
                at(32_100);
                expect(countLog("auto-switch round (") == 2, "the next drop starts a new round");
                expect(SharedConfig.currentProxy == a && countLog("round ended: no working proxy") == 2,
                        "failures younger than 2 minutes are reused: no re-check yet, stays");
                break;
            }
            case "verdict-never-answers": { // flapping, and the current proxy's check never answers (watchdog 60 s)
                SharedConfig.ProxyInfo a = proxy("a"), w = proxy("192.0.2.9"); // an address: the check of a name has an end of its own (ProxyHosts)
                seed(Arrays.asList(a), metas(a, 60_000, 200));
                net("192.0.2.9", -1, 0);
                start(w, false);
                state(0, P);
                state(100, C);
                at(69_000);
                expect(SharedConfig.currentProxy == w, "no verdict: no switch");
                at(71_000);
                expect(countLog("round ended") == 1, "the round ended after the scheduler's 60 s watchdog");
                state(72_000, P);
                expect(countLog("auto-switch after") == 2, "a new drop arms again");
                break;
            }
            case "invalid-current": {
                SharedConfig.ProxyInfo a = proxy("a"), w = proxy("w", false);
                seed(Arrays.asList(a), metas(a, 60_000, 200));
                start(w, false);
                state(0, P);
                state(100, C);
                at(10_100);
                expect(countLog("round ended") == 1, "the round ended at once (the check could not start)");
                expect(ConnectionsManager.checks.isEmpty(), "no native check of invalid settings");
                break;
            }
            case "repeated-drops-one-round": {
                SharedConfig.ProxyInfo a = proxy("a"), w = proxy("w");
                seed(Arrays.asList(a), metas(a, 60_000, 200));
                net("w", 800, -1);
                net("a", 200, 200);
                start(w, false);
                for (int i = 0; i < 9; i++) {
                    state(i * 1_000, P);
                    state(i * 1_000 + 100, C);
                }
                at(10_500);
                expect(countLog("auto-switch round (") == 1, "exactly one round from the first drop");
                expect(countLog("auto-switch after") == 1, "armed once");
                at(11_000);
                expect(SharedConfig.currentProxy == a, "switched");
                break;
            }
            case "rotation-off-no-timer": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 60_000, 100));
                start(a, false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                at(60_000);
                expect(countLog("auto-switch after") == 0 && SharedConfig.currentProxy == a && ConnectionsManager.checks.isEmpty(),
                        "auto-switch off: no timer, no checks, no switch");
                break;
            }
            case "engine-batch-at-once":   // engine: the whole first batch of 8 runs at once
            case "legacy-batch-in-two-waves": { // tgnet without engine: 4 at once, so 4 blocked ones delay the rest
                boolean engine = name.startsWith("engine");
                AppGlobalConfig.engine = engine;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[24];
                for (int i = 0; i < 8; i++) {
                    SharedConfig.ProxyInfo p = proxy("p" + i);
                    all.add(p);
                    kv[3 * i] = p;
                    kv[3 * i + 1] = 300_000L;
                    kv[3 * i + 2] = 100L + i;                          // p0 fastest before, so first in the batch
                    net("p" + i, i < 4 ? 10_000 : 1_500, i < 4 ? -1 : 300); // p0-p3 blocked now (timeout), p4-p7 fine
                }
                seed(all, metas(kv));
                // With the engine a dead proxy's check always takes its whole 10 s (459 of 459 in five emulator runs).
                net("a", engine ? 10_000 : 1_000, -1);
                start(a, false);
                state(0, P);
                // Engine: the round starts at 10 s, the candidates at 13 s (R190), and the four good ones, which only a
                // batch of 8 at once reaches in time, are there when the current proxy's own check ends at 20 s.
                long expected = engine ? 20_000 : 21_500;
                at(expected - 100);
                expect(SharedConfig.currentProxy == a, "still waiting at " + (expected - 100) + " ms");
                at(expected + 100);
                expect(SharedConfig.currentProxy != a && SharedConfig.currentProxy.settings.getAddress().compareTo("p4") >= 0,
                        (engine ? "engine" : "legacy") + ": switched at " + expected + " ms to a working proxy (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "switch-while-down": { // the user picks another broken proxy while down: no state change follows
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), x = proxy("x");
                seed(Arrays.asList(a, b, x), metas(b, 60_000, 200));
                net("x", 10_000, -1);
                start(a, false);
                state(0, P);
                userSelects(3_000, x);
                at(22_900);
                expect(SharedConfig.currentProxy == x, "the user's choice stands during its own timeout, then its own check (10 s)");
                at(23_100);
                expect(SharedConfig.currentProxy == b, "x never connected and failed its check: switched at 23 s");
                break;
            }
            case "user-pick-connects-late": { // the user's choice connects after the old timeout would have run out
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), x = proxy("x");
                seed(Arrays.asList(a, b, x), metas(b, 60_000, 100));
                net("x", 800, 250);
                start(a, false);
                state(0, P);
                userSelects(5_000, x);
                state(12_000, C);
                at(30_000);
                expect(SharedConfig.currentProxy == x, "the user's choice is kept (it answered its check)");
                expect(countChecks(x) == 1 && ConnectionsManager.sets == 0, "one check of it, no automatic switch");
                break;
            }
            case "pool-exhausted-falls-back": { // R123: a My Proxies proxy fails, My Proxies too, the list works
                SharedConfig.ProxyInfo a = proxy("a"), m2 = proxy("m2"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(b, c), metas(m2, 300_000, 150, b, 300_000, 300, c, 300_000, 200));
                net("a", 1_000, -1);
                net("m2", 1_000, -1);
                net("b", 1_000, 300);
                net("c", 1_000, 220);
                start(a, false);
                state(0, P);
                at(10_900);
                expect(SharedConfig.currentProxy == a && countChecks(m2) == 1, "My Proxies first: m2 checked and failed");
                at(12_100);
                expect(SharedConfig.currentProxy == c || SharedConfig.currentProxy == b,
                        "then the lists: switched at 12 s (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "faster-switches": { // R142 on: connected through a (400 ms), a sweep finds b at 150 ms: switch to b
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 60_000, 400));
                net("b", 1_000, 150);
                net("c", 1_500, 380);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(900);
                expect(SharedConfig.currentProxy == a, "before any answer: still a");
                at(2_400);
                expect(SharedConfig.currentProxy == a, "b answered 150 ms (a: 400 ms): both are checked once more first (round 12)");
                at(2_600);
                expect(SharedConfig.currentProxy == b, "still clearly faster (150 ms against a's 300 ms): switched to b");
                expect(ConnectionsManager.sets == 1 && countLog("switching to a clearly faster proxy") == 1, "one switch, logged");
                at(5_000);
                expect(SharedConfig.currentProxy == b, "c (380 ms) does not take it back");
                break;
            }
            case "faster-off": { // the option off (the default): nothing switches while the proxy works
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 400));
                net("b", 1_000, 150);
                start(a, false);
                state(0, C);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(5_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.sets == 0, "off: stays on a");
                break;
            }
            case "faster-not-enough": { // 320 ms against 400 ms: not 30% faster, so no switch
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 400));
                net("b", 1_000, 320);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(5_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.sets == 0, "only 20% faster: stays on a");
                break;
            }
            case "faster-waits-after-user-choice": { // the user picked a: kept 10 minutes, then a faster one is taken
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas());
                net("a", 500, 400);
                net("b", 1_000, 150);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                userSelects(0, a);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(5_000);
                expect(SharedConfig.currentProxy == a, "right after the user's choice: stays on a");
                at(11 * 60_000);
                ageWallClock(11 * 60_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(11 * 60_000 + 3_000);
                expect(SharedConfig.currentProxy == a, "11 minutes later: the results are 11 minutes old, nothing is checked (round 12: 15)");
                at(16 * 60_000);
                ageWallClock(5 * 60_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(16 * 60_000 + 3_000);
                expect(SharedConfig.currentProxy == b, "16 minutes: the screen checks again, b is checked twice faster: switched to b");
                break;
            }
            case "autoswitch-off-list": { // R140: a down, the only candidates are in a list with "Use for auto-switch" off
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(b, c), metas(b, 60_000, 200, c, 60_000, 250), false);
                start(a, false);
                state(0, P);
                at(20_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.checks.isEmpty(), "no switch, nothing checked: the list is left out");
                break;
            }
            case "slow-network-no-cascade": { // round 12: every connection takes 7 s to come up; Auto-switch at 5 s; all work
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d");
                seed(Arrays.asList(a, b, c, d), metas(b, 60_000, 300, c, 60_000, 320, d, 60_000, 340));
                for (String h : new String[]{"a", "b", "c", "d"}) net(h, 3_000, 350); // checks answer, slowly
                start(a, false);
                SharedConfig.proxyRotationTimeout = 0; // 5 s, the owner's setting
                slowConnections(7_000);
                state(0, P);
                reconnectIn(7_000);
                at(120_000);
                expect(ConnectionsManager.sets == 0, "2 minutes: no switch, the network is only slow (switches: " + ConnectionsManager.sets + ")");
                expect(SharedConfig.currentProxy == a, "a kept");
                break;
            }
            case "the-last-failures-get-their-second-try": { // REVIEW R192: a list's last failures come after its last answer
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 24; i++) {
                    all.add(proxy("p" + i));
                    net("p" + i, i < 15 ? 1_700 : 10_000, i < 15 ? 1_600 + i : -1);  // the last nine are blocked; no answer is quick enough for R252
                }
                seed(all, metas());
                start(all.get(0), false);
                state(0, P);                             // the login screen on a filtered network: only proxies get through
                SharedConfig.proxyRotationEnabled = false;
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sweep(new ArrayList<>(all));
                double done = -1;                        // all have had their second try
                for (long t = 5_000; t <= 50_000 && done < 0; t += 250) {
                    at(t);
                    boolean busy = !sch.isIdle();
                    for (SharedConfig.ProxyInfo p : all) busy |= p.checking;
                    if (!busy) done = t / 1000.0;
                }
                at(50_000);
                int checking = 0, twice = 0, wrong = 0;
                for (int i = 0; i < 24; i++) {
                    SharedConfig.ProxyInfo p = all.get(i);
                    if (p.checking) checking++;
                    if (i >= 15 && countChecks(p) >= 2 && ProxyHealth.lastCheckFailed(meta(p))) twice++; // the look asked two of them too
                    if (i < 15 && (!p.available || meta(p).failStreak > 0)) wrong++;
                }
                expect(checking == 0 && sch.isIdle(), "no row still says Checking, and the list can sort (" + checking + " do)");
                expect(twice == 9, "the nine blocked ones failed twice, and are stored so (" + twice + ")");
                expect(done > 0 && done <= 44, "nobody waits for a look that is due later: after " + done + " s");
                expect(wrong == 0, "the fifteen others are Available (" + wrong + " are not)");
                break;
            }
            case "without-a-network-checking-ends": { // REVIEW R192: nothing answers; the network comes back, Telegram does not
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    all.add(proxy("p" + i));
                    net("p" + i, 10_000, -1);
                }
                seed(all, metas(all.get(0), 20 * 60_000, 250));
                start(all.get(0), false);
                all.get(0).available = true; all.get(0).ping = 250;
                state(0, P);
                SharedConfig.proxyRotationEnabled = false;
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sweep(new ArrayList<>(all));
                at(19_900);                              // the first eight failed at 10 s; the last two still run
                expect(all.get(0).checking && !sch.isIdle(), "ten seconds after its failure a proxy may still be Checking");
                expect(countLog("does the network work") == 0 && ConnectionsManager.checks.size() == 10, "while others are checked, those will tell: no look");
                at(75_000);
                int checking = 0, stored = 0, shown = 0;
                for (SharedConfig.ProxyInfo p : all) {
                    if (p.checking || sch.isPending(p)) checking++;
                    if (meta(p) != null && meta(p).failStreak > 0) stored++;
                    if (!p.available && sch.resultCount(p) > 0) shown++;
                }
                expect(checking == 0 && sch.isIdle(), "nothing answers: no row says Checking for ever (" + checking + " do)");
                expect(shown == 10 && stored == 0, "they show as Unavailable (" + shown + "), and none is stored as failed (" + stored + ")");
                expect(sch.latestLatency(all.get(0), 60 * 60_000) == -1, "nor is an older ping still counted as its latest");
                // From here on the network is looked for once a minute; what the user asks for does not wait for that look.
                at(130_000);
                final long asked3 = countChecks(all.get(3));
                final long[] got = {0, 0};
                sch.checkNow(all.get(3), ms -> { got[0] = ms; got[1] = AndroidUtilities.now; });
                expect(all.get(3).checking && countChecks(all.get(3)) == asked3 + 1, "Check Now checks it again, from the start");
                at(170_000);
                expect(got[0] == -1 && got[1] >= 140_000 && got[1] <= 161_000, "and says so within half a minute (" + got[0] + ", " + (got[1] - 130_000) / 1000 + " s)");
                final String look = "does the network work";
                final int asked = ConnectionsManager.checks.size();
                long looks = countLog(look);
                at(470_000);
                expect(countLog(look) - looks == 5, "five minutes more: it looks for the network once a minute (" + (countLog(look) - looks) + ")");
                expect(ConnectionsManager.checks.size() - asked == 15, "three proxies each time, and nothing else is checked (" + (ConnectionsManager.checks.size() - asked) + ")");
                looks = countLog(look);
                for (long t = 471_000; t < 500_000; t += 7_000) state(t, P); // the connection's state changes, and changes
                expect(countLog(look) - looks <= 1, "nothing makes it look more often (" + (countLog(look) - looks) + ")");
                at(502_000);                             // just after a look
                looks = countLog(look);
                ApplicationLoader.networkType = 0;
                at(513_000);
                expect(countLog(look) - looks == 1, "from Wi-Fi to mobile data: it looks within 10 s (" + (countLog(look) - looks) + ")");
                ApplicationLoader.online = false;
                at(535_000);                             // (not at 530 s, when a routine look would be due without the change)
                looks = countLog(look);
                ApplicationLoader.online = true;
                at(546_000);
                expect(countLog(look) - looks == 1, "and so it does when there is a network again (" + (countLog(look) - looks) + ")");
                leave();
                looks = countLog(look);
                at(700_000);
                expect(countLog(look) == looks, "in the background it does not look (" + (countLog(look) - looks) + ")");
                for (int i = 0; i < 10; i++) net("p" + i, 500, 200 + i);
                ApplicationLoader.mainInterfacePaused = false; // (the screen's own sweep would ask them all: not here)
                ProxyCheckScheduler.getInstance().onScreenResumed(SCREEN);
                boolean together = false;
                for (long t = 700_100; t < 770_000 && !together; t += 100) {
                    at(t);
                    int n = 0, answered = 0;
                    for (SharedConfig.ProxyInfo p : all) if (p.checking) n++; else if (p.available) answered++;
                    if (n + answered > 0) { together = answered == 1 && n == 9; break; }
                }
                expect(together, "the network is back, though Telegram is not connected: within a minute the one that said so is Available, and the other nine say Checking, together");
                at(780_000);
                int available = 0;
                for (SharedConfig.ProxyInfo p : all) if (p.available && meta(p).failStreak == 0) available++;
                expect(available == 10 && sch.isIdle(), "and are Available (" + available + ")");
                // Once more, and this time only one comes back, one that no look has asked so far: its turn comes.
                for (int i = 0; i < 10; i++) net("p" + i, 10_000, -1);
                sch.recheck(new ArrayList<>(all), rows);
                at(799_900);
                final int first = ConnectionsManager.checks.size();
                at(900_000);
                final List<String> lookedAt = ConnectionsManager.checks.subList(first, ConnectionsManager.checks.size());
                SharedConfig.ProxyInfo back = null;
                for (SharedConfig.ProxyInfo p : all) if (!lookedAt.contains(p.settings.getAddress())) back = p;
                expect(back != null, "three looks have not asked them all (" + new java.util.TreeSet<>(lookedAt) + ")");
                if (back == null) break;
                net(back.settings.getAddress(), 500, 222);
                at(1_200_000);
                int failed = 0;
                for (SharedConfig.ProxyInfo p : all) if (p != back && !p.available && ProxyHealth.lastCheckFailed(meta(p))) failed++;
                expect(back.available && meta(back).failStreak == 0, "the only one that works, " + back + ", is found within 5 minutes");
                expect(failed == 9 && sch.isIdle(), "and the nine others have failed twice, the second time in a network that works (" + failed + ")");
                break;
            }
            case "what-answers-a-look-is-available": { // REVIEW R199: the app has its answer, and the row said Unavailable
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(100);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 5);
                at(300_000);
                int up = 0;
                for (SharedConfig.ProxyInfo p : all) if (p.available || p.checking) up++;
                expect(up == 0 && countLog("does the network work") > 0, "nothing answers, all hundred say Unavailable, and the network is looked for (" + up + ")");
                final SharedConfig.ProxyInfo back = all.get(41);   // the only one that works again; its second try would be among the last
                net("p41", 500, 242);
                long asked = 0, shown = 0;
                final int first = ConnectionsManager.checks.size();
                for (long t = 300_100; t < 4_000_000 && shown == 0; t += 100) {
                    at(t);
                    if (asked == 0 && ConnectionsManager.checks.subList(first, ConnectionsManager.checks.size()).contains("p41")) asked = t;
                    if (back.available) shown = t;
                }
                expect(asked > 0 && shown > 0 && shown - asked <= 1_000, "the look that it answers is its check: Available at once ("
                        + (shown == 0 ? "never" : "after " + (shown - asked) / 1000.0 + " s") + ")");
                final String row = "check " + ProxyCheckScheduler.tag(id(back)) + " started";
                final long checks = countLog(row), signs = countChecks(back);
                at(shown + 200_000);
                int failed = 0;
                for (SharedConfig.ProxyInfo p : all) if (p != back && !p.available && ProxyHealth.lastCheckFailed(meta(p))) failed++;
                expect(back.available && back.ping == 242 && meta(back).failStreak == 0 && meta(back).lastGoodLatencyMs == 242, "its answer is stored");
                expect(countLog(row) == checks, "and its row is not asked again (" + (countLog(row) - checks) + " times)");
                expect(countChecks(back) - signs <= 14, "only whether the network works, once in ten seconds as the others fail (" + (countChecks(back) - signs) + " times; REVIEW R216)");
                expect(failed == 99, "the others get their second try in a network that works (" + failed + ")");
                break;
            }
            case "a-look-answers-check-now": { // REVIEW R199: the user waits for this very answer
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(3); // each look asks all three
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 3);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                final String look = "does the network work";
                long looks = 0;
                while (AndroidUtilities.now < 100_000 || countLog(look) == looks) { // until a look a minute after another
                    looks = countLog(look);
                    at(AndroidUtilities.now + 100);
                }
                at(AndroidUtilities.now + 45_000);
                final long[] answer = {0, 0};
                sch.checkNow(all.get(1), ping -> { answer[0] = ping; answer[1] = AndroidUtilities.now; });
                at(AndroidUtilities.now + 11_000);
                expect(answer[1] == 0 && all.get(1).checking, "Check Now has failed once, and waits for a sign of the network");
                looks = countLog(look);
                net("p1", 500, 241);
                while (countLog(look) == looks && AndroidUtilities.now < 400_000) at(AndroidUtilities.now + 100);
                final long asked = AndroidUtilities.now;
                at(asked + 600);
                expect(answer[0] == 241 && all.get(1).available, "the look brings the sign and the answer (" + answer[0] + " ms, " + (answer[1] - asked) + " ms after it asked)");
                expect(sch.keepsOrder(all.get(1)), "the row stays in front of the user, who checked it");
                break;
            }
            case "a-look-after-check-now": { // REVIEW R199: the user checked a proxy in vain; later a look finds it
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(3);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 3);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                at(60_000);
                sch.checkNow(all.get(1), null);
                at(100_000);
                expect(!all.get(1).available && !all.get(1).checking && sch.keepsOrder(all.get(1)) && sch.mayHaveFailedInAnOutage(all.get(1)),
                        "it failed, its row stayed where it was, and an outage may be to blame");
                net("p1", 500, 241);
                while (!all.get(1).available && AndroidUtilities.now < 400_000) at(AndroidUtilities.now + 100);
                expect(all.get(1).available && !sch.mayHaveFailedInAnOutage(all.get(1)), "a look finds it (at " + AndroidUtilities.now / 1000 + " s)");
                expect(!sch.keepsOrder(all.get(1)), "and its row may go to the top: this was no check of the user's");
                break;
            }
            case "a-quick-look-brings-back-full-speed": { // REVIEW R199: eight silent proxies had cut the pace to 2
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(12);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 5);
                at(100_000);
                expect(firstLog(" 2 checks at once from now on") > 0 && firstLog(" 8 checks at once from now on") == 0, "two at once, since eight were silent");
                net("p7", 500, 207);
                final int first = ConnectionsManager.checks.size();
                while (!ConnectionsManager.checks.subList(first, ConnectionsManager.checks.size()).contains("p7") && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                final long t = AndroidUtilities.now;                // a look asks it, and it answers half a second later
                at(t + 600);
                while (!ProxyCheckScheduler.getInstance().isIdle() && AndroidUtilities.now < t + 200_000) at(AndroidUtilities.now + 100);
                expect(AndroidUtilities.now - t <= 21_000, "a quick answer: the other eleven are asked eight at once (done after " + (AndroidUtilities.now - t) / 1000 + " s)");
                break;
            }
            case "a-slow-look-proves-no-quick-link": { // REVIEW R189, R199: it answers after 3 s
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(12);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 5);
                at(100_000);
                net("p7", 3_000, 900);
                while (!all.get(7).available && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(all.get(7).ping == 900 && firstLog(" 8 checks at once from now on") == 0, "the pace stays as low as the link may need it");
                break;
            }
            default:
                return false;
        }
        return true;
    }

    /** A proxy screen is open, and the proxy in use dies (REVIEW R200). */
    static boolean screens(String name) throws Exception {
        switch (name) {
            case "the-fastest-has-died": { // REVIEW R200: the user comes to the screen for another proxy; results are 5 minutes old
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                expect(ConnectionsManager.checks.isEmpty(), "no screen is open: nothing is asked");
                screen(all, 8);
                expect(fastest(all) == all.get(1), "\"Connect to the fastest\" leads to another at once, not to the one that has not connected for 30 s (" + fastest(all) + ")");
                at(99_900);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "that one is asked, and no other as long as it may still answer " + ConnectionsManager.checks);
                at(100_700);
                expect(new HashSet<>(ConnectionsManager.checks).size() == 8 && ConnectionsManager.checks.size() == 8, "it has failed: the others on screen are asked whether they still work " + ConnectionsManager.checks);
                expect(fastest(all) == all.get(1) && all.get(1).availableCheckTime > 100_000, "the one it leads to has answered just now");
                at(140_000);
                expect(!all.get(0).available && ProxyHealth.lastCheckFailed(meta(all.get(0))), "a second try, and the dead one is Unavailable");
                expect(ConnectionsManager.checks.size() == 10, "nothing else is asked, but for whether the network works (" + ConnectionsManager.checks.size() + " checks)");
                break;
            }
            case "the-fastest-dies-on-screen": { // REVIEW R200: the screen is open, and nothing on it changes by itself
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                all.get(29).ping = 0; // as after an update from a Telegram without Proxy Lists: "available", and no ping yet
                screen(all, 8);
                blocked(0, 0);
                state(60_000, P);
                at(69_900);
                expect(fastest(all) == all.get(0) && ConnectionsManager.checks.isEmpty(), "for 10 s it may still connect: \"Connecting to the fastest\"");
                final long t = untilAnotherIsOffered(all, all.get(0), 60_000);
                expect(t > 0 && t <= 70_100 && fastest(all) == all.get(1), "then the row leads to another (" + fastest(all) + ", " + (t - 60_000) / 1000.0 + " s after the drop)");
                break;
            }
            case "the-screen-opens-in-time": { // REVIEW R200: 5 s after the drop
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(65_000);
                screen(all, 8);
                at(69_900);
                expect(ConnectionsManager.checks.isEmpty(), "it has its 10 s, also in front of the user");
                at(70_100);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "and is asked then " + ConnectionsManager.checks);
                break;
            }
            case "the-screens-hear-of-a-failure": { // REVIEW R200: the row goes on saying Checking; "the fastest" may be another now
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(1, 1);
                SharedConfig.proxyEnabled = false;
                final long[] told = {0};
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> told[0] = AndroidUtilities.now, NotificationCenter.proxyChecksStarted);
                screen(all, 8);
                at(60_000);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                at(70_100);
                expect(told[0] >= 70_000 && all.get(1).checking && all.get(1).available, "they are told when its first try fails (at " + told[0] / 1000.0 + " s)");
                break;
            }
            case "an-unavailable-one-was-chosen": { // REVIEW R200: it gets no second try, and the others on screen are asked all the same
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(5, 5);
                screen(all, 8);
                ProxyCheckScheduler.getInstance().checkNow(all.get(5), null);
                at(50_000);
                expect(ProxyHealth.lastCheckFailed(meta(all.get(5))), "it is Unavailable");
                final int before = ConnectionsManager.checks.size();
                userSelects(60_000, all.get(5));
                state(60_100, P);
                at(80_700);
                expect(countLog("an outage? asking " + ProxyCheckScheduler.tag(id(all.get(0)))) == 1, "nobody has answered since the app started: one that worked is asked whether the network does (R222)");
                expect(ConnectionsManager.checks.size() == before + 1 + 8, "it is asked after 10 s, and when it has failed the seven others are (" + (ConnectionsManager.checks.size() - before) + " checks)");
                ProxyCheckScheduler.getInstance().checkNow(all.get(20), null); // the rows look again whenever a check starts
                at(95_000);
                expect(ConnectionsManager.checks.size() == before + 1 + 9, "its failure is new: it is not asked again with every other one (" + (ConnectionsManager.checks.size() - before) + " checks)");
                break;
            }
            case "a-dead-proxy-that-seems-connected": { // REVIEW R112, R200: with the engine it is "connected" for seconds, again and again
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                blocked(0, 0);
                state(60_000, P);
                state(60_300, C);
                at(69_000);
                expect(fastest(all) == all.get(0), "it seems connected: nobody knows yet");
                final long t = untilAnotherIsOffered(all, all.get(0), 60_000);
                expect(t > 0 && t <= 80_100, "10 s after its drop it is asked, whatever the connection says, and it fails (another is offered after " + (t - 60_000) / 1000.0 + " s)");
                break;
            }
            case "a-dead-proxy-that-flaps": { // REVIEW R200, as in emulator run 51042073871: accepted, then silence
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                final long[] drops = {4_093, 9_103, 17_102, 33_357, 50_547, 68_796, 88_174}, ups = {4_096, 9_104, 17_357, 34_547, 52_792, 72_171, 91_802};
                for (int i = 0; i < 4; i++) { state(60_000 + drops[i], P); state(60_000 + ups[i], C); }
                at(96_000);
                screen(all, 8);
                expect(fastest(all) == all.get(1), "\"connected\" for the fourth time in half a minute: the row leads to another at once (" + fastest(all) + ")");
                at(106_800);
                expect(all.get(1).availableCheckTime > 106_000, "and that one has answered as soon as the one in use has failed");
                boolean same = true;
                for (int i = 4; i < 7; i++) { state(60_000 + drops[i], P); same &= fastest(all) == all.get(1); state(60_000 + ups[i], C); same &= fastest(all) == all.get(1); }
                expect(same, "whatever the connection says next");
                break;
            }
            case "a-flapping-connection-that-works": { // REVIEW R200: a weak network, and the proxy answers its check
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                boolean same = true;
                for (long t = 60_000; t < 230_000; t += 100) {
                    if (t % 20_000 == 0) state(t, P);
                    if (t % 20_000 == 1_500) state(t, C);
                    at(t);
                    same &= fastest(all) == all.get(t < 120_000 ? 0 : 1); // the first change of the state is no drop: nothing was known before
                }
                expect(same, "it stays the fastest, also while it is asked again; at its third drop within 3 minutes the next one is (R239)");
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0", "p0", "p0", "p0")), "it is asked after 10 s, then every 40 s, and nobody else is " + ConnectionsManager.checks);
                break;
            }
            case "a-drop-the-screen-survives": { // REVIEW R200: the proxy works, Telegram reconnects through it
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                state(60_000, P);
                state(62_000, C);
                boolean same = true;
                for (long t = 62_000; t <= 200_000; t += 100) { at(t); same &= fastest(all) == all.get(0); }
                expect(same, "it stays \"Connected to the fastest\"");
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "the drop costs one check, of itself " + ConnectionsManager.checks);
                break;
            }
            case "a-drop-long-healed": { // REVIEW R200
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                state(60_000, P);
                state(62_000, C);
                state(80_000, ConnectionsManager.ConnectionStateUpdating); // as Telegram says while it catches up
                state(81_000, C);
                at(93_000);
                screen(all, 8);
                at(150_000);
                expect(ConnectionsManager.checks.isEmpty(), "its connection has held for 30 s: nothing to ask " + ConnectionsManager.checks);
                break;
            }
            case "a-slow-reconnect": { // REVIEW R190, R200: a slow link, on which other checks would take the room it needs
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                net("p0", 6_000, 2_400);
                state(60_000, P);
                at(76_100);
                expect(fastest(all) == all.get(1) && all.get(0).available, "it has answered, 2.4 s: \"Connect to the fastest\" follows");
                ProxyCheckScheduler.getInstance().request(all.get(0), CheckQueue.Priority.VISIBLE, false); // the user scrolls away and back
                state(78_000, C);
                at(200_000);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "it is not asked again, and no other proxy is " + ConnectionsManager.checks);
                break;
            }
            case "a-wave-of-dead-ones": { // REVIEW R200: blocked together: the five next fastest are dead as well, and nobody knows
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 5);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(91_000);
                final SharedConfig.ProxyInfo first = fastest(all);
                expect(first == all.get(1), "the next fastest is offered, by its answer of 5 minutes ago");
                userSelects(91_000, first);
                boolean same = true;
                for (long t = 91_000; t < 100_900; t += 100) { at(t); same &= fastest(all) == first; }
                expect(same, "\"Connecting to the fastest\" for 10 s, whatever becomes of the others");
                at(101_100);
                final SharedConfig.ProxyInfo second = fastest(all);
                expect(second == all.get(6) && second.availableCheckTime > 100_000, "it does not connect: the next one offered has answered just now (" + second + ")");
                userSelects(101_100, second);
                state(102_600, C);
                same = true;
                for (long t = 102_600; t < 200_000; t += 100) { at(t); same &= fastest(all) == second; }
                expect(same, "\"Connected to the fastest\", also when the dead ones have their second tries");
                break;
            }
            case "the-user-has-another-already": { // REVIEW R200: connected through the next one before the dead one's check ends
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(91_000, all.get(1));
                state(92_500, C);
                at(200_000);
                expect(countChecks(all.get(0)) == 2 && countChecks(all.get(1)) == 1 && ConnectionsManager.checks.size() == 3,
                        "the rows on screen are not asked: Telegram has its proxy " + ConnectionsManager.checks);
                break;
            }
            case "a-slower-network-since": { // REVIEW R200: the trouble came with another network; everything is slower on it
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                for (int i = 1; i < 30; i++) net("p" + i, 1_200, 600 + i);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(101_400);
                expect(fastest(all) == all.get(1) && all.get(1).ping == 601, "one that has answered now (601 ms), not one that was not asked and had 208 ms before (" + fastest(all) + ")");
                userSelects(101_400, all.get(1));
                state(103_000, C);
                expect(fastest(all) == all.get(1), "\"Connected to the fastest\"");
                break;
            }
            case "the-whole-list-has-died": { // REVIEW R195, R200: a minute after its proxies answered; its source has two new ones
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                final StringBuilder doc = new StringBuilder("#profile-title: L1\n");
                for (int i = 0; i < 100; i++) doc.append("tg://proxy?server=p").append(i).append("&port=443&secret=").append(SECRET).append("#Germany\n");
                SimHttp.serve("https://example.com/list.txt", twoProxies(doc.toString()));
                net("p1.example.com", 500, 300);
                net("p2.example.com", 500, 350);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 60 * 60_000L;
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(109_900);
                expect(ConnectionsManager.checks.size() == 8 && SimHttp.requested.isEmpty(), "the one in use, then the seven others on screen: nothing more until they have failed (" + ConnectionsManager.checks.size() + " checks)");
                SharedConfig.ProxyInfo found = null;
                for (long t = 110_000; t < 400_000 && found == null; t += 100) {
                    at(t);
                    final SharedConfig.ProxyInfo f = fastest(new ArrayList<>(SharedConfig.proxyList));
                    if (f != null && !f.checking && f.availableCheckTime > 90_000) found = f;
                }
                expect(found != null && found.settings.getAddress().equals("p1.example.com") && AndroidUtilities.now <= 112_000,
                        "then the list is updated before its time, and a new one is offered (" + found + ", " + (AndroidUtilities.now - 90_000) / 1000.0 + " s after the screen opened)");
                break;
            }
            case "the-only-one-left-is-far-down": { // REVIEW R200: and the source has nothing new, or was asked a moment ago
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                net("p60", 500, 260);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                while (all.get(60).availableCheckTime < 90_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(60) && AndroidUtilities.now <= 210_000, "the rest of the list is asked by itself, and it is found (" + (AndroidUtilities.now - 90_000) / 1000 + " s)");
                break;
            }
            case "the-search-goes-on": { // REVIEW R200: the user leaves the screen in the middle of it, and comes back
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                net("p60", 500, 260);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(140_000);
                final int before = ConnectionsManager.checks.size();
                closeScreen();
                at(170_000);
                expect(before < 40 && ConnectionsManager.checks.size() == before, "the screen is closed: nothing is asked");
                screen(all, 8);
                while (all.get(60).availableCheckTime < 90_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(60) && AndroidUtilities.now <= 300_000, "open again, it goes on with the rest (found after " + (AndroidUtilities.now - 170_000) / 1000 + " s)");
                break;
            }
            case "a-dead-list-behind-a-filter": { // REVIEW R112, R195, R200: Telegram is "connected" most of the time
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                final StringBuilder doc = new StringBuilder("#profile-title: L1\n");
                for (int i = 0; i < 100; i++) doc.append("tg://proxy?server=p").append(i).append("&port=443&secret=").append(SECRET).append("#Germany\n");
                SimHttp.serve("https://example.com/list.txt", twoProxies(doc.toString()));
                net("p1.example.com", 500, 300);
                net("p2.example.com", 500, 350);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 60 * 60_000L;
                final long[] drops = {4_093, 9_103, 17_102, 33_357, 50_547}, ups = {4_096, 9_104, 17_357, 34_547, 52_792};
                for (int i = 0; i < 4; i++) { state(60_000 + drops[i], P); state(60_000 + ups[i], C); }
                screen(all, 8); // at 94.5 s
                SharedConfig.ProxyInfo found = null;
                for (long t = 94_600; t < 400_000 && found == null; t += 100) {
                    if (t == 110_500) state(110_500, P);
                    if (t == 112_800) state(112_800, C);
                    at(t);
                    final SharedConfig.ProxyInfo f = fastest(new ArrayList<>(SharedConfig.proxyList));
                    if (f != null && !f.checking && f.availableCheckTime > 94_600) found = f;
                }
                expect(found != null && found.settings.getAddress().equals("p1.example.com") && AndroidUtilities.now <= 117_000,
                        "the list is updated, and a new one is offered (" + found + ", " + (AndroidUtilities.now - 94_547) / 1000.0 + " s after the screen opened)");
                break;
            }
            case "a-short-screen-behind-a-filter": { // REVIEW R200: the same with only three rows on screen
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                final StringBuilder doc = new StringBuilder("#profile-title: L1\n");
                for (int i = 0; i < 100; i++) doc.append("tg://proxy?server=p").append(i).append("&port=443&secret=").append(SECRET).append("#Germany\n");
                SimHttp.serve("https://example.com/list.txt", twoProxies(doc.toString()));
                net("p1.example.com", 500, 300);
                net("p2.example.com", 500, 350);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 60 * 60_000L;
                state(60_000, P);
                at(90_000);
                screen(all, 3);
                state(105_000, C);                       // "connected" for a moment: the second try of the one in use goes
                state(107_500, P);
                SharedConfig.ProxyInfo found = null;
                for (long t = 107_600; t < 400_000 && found == null; t += 100) {
                    at(t);
                    final SharedConfig.ProxyInfo f = fastest(new ArrayList<>(SharedConfig.proxyList));
                    if (f != null && !f.checking && f.availableCheckTime > 90_000) found = f;
                }
                expect(found != null && found.settings.getAddress().equals("p1.example.com") && AndroidUtilities.now <= 112_000,
                        "the new ones do not wait for that, nor for the 97 others (" + found + ", " + (AndroidUtilities.now - 90_000) / 1000.0 + " s after the screen opened)");
                break;
            }
            case "check-now-asks-one": { // REVIEW R200: the rows are asked again only when Telegram is in trouble
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                at(60_000);
                ageWallClock(11 * 60_000L); // the results on screen are 16 minutes old now
                ProxyCheckScheduler.getInstance().checkNow(all.get(3), null);
                at(100_000);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p3")), "Check Now asks that one " + ConnectionsManager.checks);
                break;
            }
            case "rows-of-the-trouble-before": { // REVIEW R200: their late failures say nothing about the new one in use
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 7);
                net("p6", 500, 206);
                screen(all, 8);
                state(60_000, P);
                at(81_000);                              // p0 has failed, and seven others are asked: p6 answers
                expect(fastest(all) == all.get(6), "p6 is offered");
                userSelects(81_000, all.get(6));
                state(82_000, C);
                state(84_000, N);
                state(86_000, P);
                final long before = countLog("started (running") - countLog("), second try");
                at(95_900);                              // p1 to p7 have failed at 90 s
                final long more = countLog("started (running") - countLog("), second try") - before;
                expect(more == 0 && fastest(all) == all.get(6), "p6 has its 10 s on the network that is back (" + more + " checks but for second tries)");
                expect(countLog("an outage? asking") == 1 && countLog("does the network work?") == 0, "one question about the network at a time (REVIEW R216)");
                break;
            }
            case "one-of-them-answers": { // REVIEW R200: the rest of the list is not asked
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                net("p7", 500, 207);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(105_000);
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyListsUpdated); // another list has been updated
                at(300_000);
                expect(fastest(all) == all.get(7) && new HashSet<>(ConnectionsManager.checks).size() == 8, "one on screen works: the others are left alone (" + new HashSet<>(ConnectionsManager.checks).size() + " proxies asked)");
                break;
            }
            case "a-tap-in-the-middle": { // REVIEW R200: the list is dead, and the user tries one after another
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                net("p60", 500, 260);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(105_000, fastest(all));
                final int before = ConnectionsManager.checks.size();
                at(112_000);
                expect(ConnectionsManager.checks.size() > before, "another choice does not end the search (" + (ConnectionsManager.checks.size() - before) + " more checks)");
                while (all.get(60).availableCheckTime < 90_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(60) && AndroidUtilities.now <= 500_000, "the one that works is found (" + (AndroidUtilities.now - 90_000) / 1000 + " s)");
                break;
            }
            case "a-tap-once-they-have-answered": { // REVIEW R200: what they said a moment ago still holds
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(101_000);                             // p0 has failed, the seven others on screen have answered
                userSelects(102_000, all.get(1));
                state(102_100, P);
                state(103_000, C);
                ProxyCheckScheduler.getInstance().checkNow(all.get(5), null);
                at(125_000);
                long others = 0;
                for (int i : new int[]{2, 3, 4, 6, 7}) others += countChecks(all.get(i));
                expect(others == 5 && countChecks(all.get(5)) == 2, "the user checks one of them: the others are not asked again (" + others + " checks of five)");
                break;
            }
            case "the-next-one-dies-too": { // REVIEW R200: it has answered and is connected, and seconds later it is blocked as well
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(101_000);
                final SharedConfig.ProxyInfo next = fastest(all);
                userSelects(101_000, next);
                state(102_000, C);
                at(115_000);
                blocked(1, 3);
                state(115_000, P);
                final long t = untilAnotherIsOffered(all, next, 900_000);
                expect(next == all.get(1) && t > 0 && t <= 162_000, "another one is offered (" + (t == 0 ? "never" : (t - 115_000) / 1000.0 + " s after its death") + ")");
                at(t + 1_000);
                final SharedConfig.ProxyInfo third = fastest(all);
                expect(third == all.get(4) && third.availableCheckTime > 160_000, "one that has answered since: those that had answered with it are asked again, as two of them have died with it (" + third + ")");
                blocked(4, 4);
                final long t2 = t + 1_000;
                userSelects(t2, third);
                final long t3 = untilAnotherIsOffered(all, third, 900_000);
                expect(t3 > 0 && t3 <= t2 + 20_200, "that one never connects: 10 s, and its check (" + (t3 == 0 ? "never" : (t3 - t2) / 1000.0 + " s") + ")");
                break;
            }
            case "it-dies-on-a-weak-network": { // REVIEW R200: where no connection holds for 30 s
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                for (long t = 60_000; t < 300_000; t += 20_000) { state(t, P); state(t + 1_500, C); }
                at(300_000);
                blocked(0, 0);
                state(300_000, P);
                final long t = untilAnotherIsOffered(all, all.get(0), 900_000);
                expect(t > 0 && t <= 345_000, "another one is offered (" + (t == 0 ? "never" : (t - 300_000) / 1000.0 + " s after its death") + ")");
                break;
            }
            case "a-tap-asks-nobody": { // REVIEW R200, as in emulator run 51052148642: the screen draws its rows before the scheduler hears of the choice
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 1);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(102_000, all.get(1));
                state(102_100, P);
                at(116_000);                             // Telegram has tried p1 for 14 s, longer than it is patient; p2 answered before that
                final long before = countChecks(all.get(2));
                SharedConfig.currentProxy = all.get(2);  // ProxyListActivity.connectTo
                for (SharedConfig.ProxyInfo row : rows) ProxyCheckScheduler.getInstance().request(row, CheckQueue.Priority.VISIBLE, false);
                userSelects(116_000, all.get(2));
                state(116_300, C);
                at(125_900);
                expect(before == 1 && countChecks(all.get(2)) == 1, "the chosen one gets 10 s of its own: a check now would only be in its way (" + (countChecks(all.get(2)) - before) + " checks)");
                at(127_000);
                expect(countChecks(all.get(2)) == 2, "then it is asked");
                break;
            }
            case "another-one-is-found": { // REVIEW R200, as in emulator run 51052148642: rows that come on screen later are not asked any more
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(101_000, all.get(1));
                at(101_100);
                ProxyCheckScheduler.getInstance().request(all.get(8), CheckQueue.Priority.VISIBLE, false);
                at(101_900);
                expect(countChecks(all.get(8)) == 1, "until Telegram is connected again, a row that comes on screen is asked");
                state(102_000, C);
                for (int i = 9; i < 16; i++) ProxyCheckScheduler.getInstance().request(all.get(i), CheckQueue.Priority.VISIBLE, false);
                at(102_200);
                int more = 0;
                for (int i = 9; i < 16; i++) more += countChecks(all.get(i));
                expect(more == 0, "then no more: it is connected through one that has answered (" + more + " checks)");
                state(104_000, P);
                ProxyCheckScheduler.getInstance().request(all.get(9), CheckQueue.Priority.VISIBLE, false);
                at(104_100);
                expect(countChecks(all.get(9)) == 1, "but when that connection drops as well, they are");
                break;
            }
            case "another-choice-on-a-weak-network": { // REVIEW R200: the one in use has answered; the user picks another, a dead one
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(3, 3);
                screen(all, 8);
                for (long t = 60_000; t < 100_000; t += 20_000) { state(t, P); state(t + 1_500, C); }
                userSelects(100_000, all.get(3));
                state(100_100, P);
                at(119_800);
                final int before = ConnectionsManager.checks.size();
                at(120_800);
                expect(countChecks(all.get(3)) == 1 && ConnectionsManager.checks.size() == before + 6 && fastest(all) == all.get(0), "it gets 10 s, not 40: it has failed, the others on screen have been asked, and one that works is offered (" + fastest(all) + ")");
                break;
            }
            case "the-last-choice-fails-late": { // REVIEW R200: the one in use now has answered: that is not its failure
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(90_500);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                userSelects(95_000, all.get(1));
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                at(96_000);
                expect(all.get(1).availableCheckTime > 95_000 && all.get(0).checking, "it has answered, and the check of the last one runs");
                final int before = ConnectionsManager.checks.size();
                at(104_000);
                expect(ConnectionsManager.checks.size() == before, "the last one fails: the others have answered since the trouble began, and are not asked again (" + (ConnectionsManager.checks.size() - before) + " more checks)");
                at(106_500);
                rowsNow(all.subList(0, 8));
                expect(!all.get(1).checking, "nor is the new one, when its row comes on screen: it has answered 11 s ago");
                break;
            }
            case "the-next-one-dies-and-flaps": { // REVIEW R112, R200: as the-next-one-dies-too, but Telegram is "connected" through it again and again
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(101_000, fastest(all));
                state(102_000, C);
                at(115_000);
                blocked(1, 3);
                blocked(8, 29);
                for (long t = 119_000; t < 160_000; t += 16_500) { state(t, P); state(t + 200, C); }
                at(162_500);
                expect(fastest(all) == all.get(4) && all.get(4).availableCheckTime > 160_000, "it fails while Telegram is \"connected\": those on screen are asked at once, and one that has answered is offered (" + fastest(all) + ")");
                state(168_500, P); state(168_700, C);
                at(179_000);
                expect(!all.get(1).available && !all.get(1).checking, "its second try has failed as well: Unavailable");
                rowsNow(all.subList(8, 16));
                at(179_500);
                expect(all.subList(8, 16).stream().allMatch(i -> i.checking), "\"connected\" through it means nothing: the user scrolls, and the rows that come on screen are asked");
                break;
            }
            case "a-choice-that-has-not-answered": { // REVIEW R200: Telegram is "connected" through it, as through any dead one with the engine
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 21);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(101_000);
                rowsNow(all.subList(8, 16));
                userSelects(102_000, all.get(12));
                state(102_500, C);
                at(105_000);
                rowsNow(all.subList(22, 30));
                at(105_500);
                expect(all.get(12).available && all.get(12).checking && all.subList(22, 30).stream().allMatch(i -> i.checking),
                        "it has not answered yet: the user scrolls on, and the rows that come on screen are asked");
                final long t = untilAnotherIsOffered(all, all.get(12), 100_000);
                expect(all.get(22).availableCheckTime < 111_000 && t > 0 && t <= 121_500 && fastest(all) == all.get(22), "they are asked before those that have passed by, and one that works is offered as soon as the choice has failed (" + fastest(all) + " after " + (t - 102_000) / 1000.0 + " s)");
                break;
            }
            case "test-all-while-it-only-connects": { // REVIEW R200: a weak network; the one in use has answered, the five faster ones are dead
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 4);
                userSelects(10_000, all.get(5));
                state(11_000, C);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(95_000);
                expect(all.get(5).availableCheckTime > 90_000 && all.get(5).available, "it has answered, and Telegram goes on connecting");
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                boolean same = true;
                for (long t = 95_000; t < 112_000; t += 100) { at(t); same &= fastest(all) == all.get(5); }
                expect(same, "Test All: the row stays with it, and leads to none of those that are being asked, though they were faster");
                break;
            }
            case "the-search-goes-on-without-the-engine": { // REVIEW R200: the user leaves in the middle of it, and the last to fail is the one in use, for the second time
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L, false);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(101_000, fastest(all));
                rows = new ArrayList<>(all.subList(1, 3)); // the user has scrolled up to the list's card: two rows are left
                state(102_000, C);
                at(115_000);
                blocked(0, 99);
                net("p1", 5_500, -1);
                net("p90", 500, 290);
                state(115_000, P);
                at(175_000);
                final long asked = countChecks(all.get(1));
                state(180_000, C);                       // for a moment: the second tries go
                state(180_300, P);
                while (countChecks(all.get(1)) == asked && AndroidUtilities.now < 400_000) at(AndroidUtilities.now + 100);
                expect(AndroidUtilities.now < 200_000 && all.stream().filter(i -> i.checking).count() > 50, "the one in use has its second try, and the rest of the list is being asked (" + AndroidUtilities.now / 1000.0 + " s)");
                closeScreen();
                final long back = AndroidUtilities.now + 10_000;
                at(back);
                expect(!all.get(1).available, "that has failed, the last of those that ran");
                screen(all.subList(1, 100), 2);
                while (all.get(90).availableCheckTime < 115_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(90) && AndroidUtilities.now <= back + 130_000, "the search goes on when the screen is back (found after " + (AndroidUtilities.now - back) / 1000 + " s)");
                break;
            }
            case "the-search-goes-on-after-the-next": { // REVIEW R200: the next one worked for a while; then the whole list is dead
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                userSelects(101_000, fastest(all));
                state(102_000, C);
                at(115_000);
                blocked(0, 99);
                net("p90", 500, 290);
                state(115_000, P);
                at(172_000);                             // it has failed, and those on screen: the rest is asked
                state(180_000, C);                       // for a moment, as with the engine: the second tries go
                state(180_300, P);
                at(192_000);
                closeScreen();
                at(193_000);
                screen(all, 8);
                while (all.get(90).availableCheckTime < 115_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(90) && AndroidUtilities.now <= 330_000, "the search goes on when the screen is back, though the one in use has failed a second time (found after " + (AndroidUtilities.now - 193_000) / 1000 + " s)");
                break;
            }
            case "connected-through-the-only-one-that-answers": { // REVIEW R200: the user has scrolled down; those above are not asked
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 98);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 60 * 60_000L;
                state(60_000, P);
                at(90_000);
                final List<SharedConfig.ProxyInfo> down = new ArrayList<>(all);
                Collections.reverse(down);
                screen(down, 8);
                at(101_000);
                expect(all.get(99).availableCheckTime > 100_000 && fastest(all) == all.get(99), "it has answered, and is offered (" + fastest(all) + ")");
                userSelects(101_000, all.get(99));
                state(102_500, C);
                boolean same = true;
                for (long t = 102_500; t < 132_000; t += 100) { at(t); same &= fastest(all) == all.get(99); }
                expect(same, "it is \"Connected to the fastest\", not one with a lower ping that nobody has asked since");
                for (long t = 132_000; t < 400_000; t += 100) { at(t); same &= fastest(all) == all.get(99); }
                expect(same, "also when the trouble is over: what the others said before it is still in doubt (" + fastest(all) + ")");
                expect(SimHttp.requested.isEmpty() && new HashSet<>(ConnectionsManager.checks).size() == 9, "somebody answers: the list is not updated before its time, nor the rest asked (" + SimHttp.requested.size() + " updates, " + new HashSet<>(ConnectionsManager.checks).size() + " proxies asked)");
                break;
            }
            case "a-choice-while-it-flaps": { // REVIEW R200: "connected" is still the dead one's when the user picks another
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P); state(60_300, C); state(67_000, P); state(67_300, C);
                at(70_000);
                screen(all, 8);
                userSelects(71_000, all.get(1));
                state(71_100, P);
                state(72_000, C);
                boolean same = true;
                for (long t = 72_000; t < 120_000; t += 100) { at(t); same &= fastest(all) == all.get(1); }
                expect(same, "the chosen one is no flapping connection: \"Connected to the fastest\"");
                break;
            }
            case "an-answer-beats-an-old-ping": { // REVIEW R200: the results are 20 minutes old, and all are asked again
                final List<SharedConfig.ProxyInfo> all = working(30, 20 * 60_000L);
                for (int i = 0; i < 30; i++) all.get(i).ping = 100 + i; // everything was faster then
                blocked(0, 6);
                SharedConfig.proxyEnabled = false; // Telegram is connected, but not through p0
                screen(all, 8);
                at(400);
                expect(fastest(all) == all.get(0), "before any answer, the fastest of 20 minutes ago");
                boolean answered = true;
                for (long t = 600; t < 10_000; t += 100) { at(t); answered &= fastest(all) != null && !fastest(all).checking; }
                expect(answered, "from the first answer on, one that has answered now, never a silent one by its old ping");
                at(60_000);
                expect(fastest(all) == all.get(7) && all.get(7).ping == 207, "in the end the fastest of those that work");
                break;
            }
            case "connected-through-a-slower-one": { // REVIEW R200: 20 minutes later the screen asks them all again
                final List<SharedConfig.ProxyInfo> all = working(30, 20 * 60_000L);
                SharedConfig.currentProxy = all.get(4);
                screen(all, 8);
                boolean said = false;
                for (long t = 0; t < 10_000; t += 100) { at(t); said |= fastest(all) == all.get(4); }
                expect(!said, "the row never calls it the fastest");
                SharedConfig.currentProxy = all.get(0);
                expect(fastest(all) == all.get(0), "only the fastest");
                break;
            }
            case "connected-through-the-fastest": { // REVIEW R200: and its answer comes last
                final List<SharedConfig.ProxyInfo> all = working(30, 20 * 60_000L);
                net("p0", 4_000, 200);
                screen(all, 8);
                boolean same = true;
                for (long t = 0; t < 10_000; t += 100) { at(t); same &= fastest(all) == all.get(0); }
                expect(same, "\"Connected to the fastest\" does not wait for its check");
                break;
            }
            case "a-failed-one-is-the-last-choice": { // REVIEW R200: nobody has answered yet
                final List<SharedConfig.ProxyInfo> all = working(3, 20 * 60_000L);
                net("p0", 5_000, -1);
                net("p1", 9_000, 201);
                net("p2", 9_000, -1);
                state(100, P);
                screen(all, 3);
                expect(fastest(all) == all.get(0), "all are asked: the fastest of 20 minutes ago");
                at(5_500);
                expect(fastest(all) == all.get(1), "it has failed once: the next one");
                at(8_000);
                expect(fastest(all) == all.get(1), "still");
                net("p1", 9_000, -1);
                at(9_600);
                expect(fastest(all) == all.get(1) && !all.get(1).checking, "that one has answered");
                break;
            }
            case "a-dead-list-of-one": { // REVIEW R200: there is no other
                final List<SharedConfig.ProxyInfo> all = working(1, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 1);
                expect(fastest(all) == all.get(0) && all.get(0).checking, "asked again; until it fails it may be the network's fault");
                at(100_100);
                expect(fastest(all) == null && ProxyCheckScheduler.getInstance().isPending(all.get(0)), "it has failed: \"Checking\"");
                state(106_000, C);                       // for a moment, as with the engine: its second try goes
                state(106_300, P);
                boolean offered = false;
                for (long t = 106_300; t < 200_000; t += 100) { at(t); offered |= fastest(all) != null; }
                expect(!offered && countLog("second try") >= 2 && !ProxyCheckScheduler.getInstance().isPending(all.get(0)), "then \"No answer\", and it is not offered during its second try either");
                break;
            }
            case "back-in-the-app": { // REVIEW R200: "connecting" in the background proves nothing
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                at(50_000);
                leave();
                state(60_000, P);
                at(500_000);
                expect(ConnectionsManager.checks.isEmpty(), "in the background nothing is asked");
                resume();
                at(509_900);
                expect(ConnectionsManager.checks.isEmpty() && fastest(all) == all.get(0), "back in the app it has its 10 s");
                at(510_100);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "then it is asked " + ConnectionsManager.checks);
                break;
            }
            case "no-network-no-verdict": { // REVIEW R200
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                state(60_000, P);
                state(63_000, N);
                at(300_000);
                expect(ConnectionsManager.checks.isEmpty() && fastest(all) == all.get(0), "without a network nobody is to blame");
                state(300_000, P);
                at(309_900);
                expect(ConnectionsManager.checks.isEmpty(), "the network is back: it has its 10 s");
                at(310_100);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "then it is asked " + ConnectionsManager.checks);
                break;
            }
            case "a-drop-after-a-hold": { // REVIEW R200: every trouble counts its own time, and doubts nobody at first
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                screen(all, 8);
                state(60_000, P);
                at(81_000);
                expect(ConnectionsManager.checks.size() == 8, "the first one: the one in use and the others on screen are asked (" + ConnectionsManager.checks + ")");
                userSelects(82_000, all.get(1));
                state(83_000, C);
                at(200_000);
                blocked(1, 1);
                int before = ConnectionsManager.checks.size();
                state(200_000, P);
                at(209_900);
                expect(ConnectionsManager.checks.size() == before && fastest(all) == all.get(1), "a new one, after two minutes: again it has its 10 s");
                at(219_900);
                expect(ConnectionsManager.checks.size() == before + 1, "it is asked alone at first");
                at(221_000);
                expect(ConnectionsManager.checks.size() == before + 1 + 7, "and the others when it has failed, though they had answered in the trouble before (" + (ConnectionsManager.checks.size() - before) + " checks)");
                before = ConnectionsManager.checks.size();
                userSelects(222_000, all.get(2));
                state(223_000, C);
                at(300_000);
                before = ConnectionsManager.checks.size();
                blocked(3, 3);
                userSelects(300_000, all.get(3));        // no trouble at all: the user wants this one, and it is dead
                state(300_100, P);
                at(310_200);
                expect(ConnectionsManager.checks.size() == before + 1, "chosen while all was well: a trouble of its own");
                at(321_000);
                expect(ConnectionsManager.checks.size() > before + 4, "with its own doubts (" + (ConnectionsManager.checks.size() - before) + " checks)");
                break;
            }
            case "a-covered-screen": { // REVIEW R200: a chat was opened over the proxy screen, from a notification
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 0);
                screen(all, 8);
                at(50_000);
                screenPaused();
                state(60_000, P);
                at(300_000);
                expect(ConnectionsManager.checks.isEmpty(), "nobody looks at it: nothing is asked " + ConnectionsManager.checks);
                screenResumed();
                at(300_020);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "it is in front again: the proxy in use is asked at once " + ConnectionsManager.checks);
                at(311_000);
                expect(fastest(all) == all.get(1), "and another is offered");
                break;
            }
            case "covered-during-the-look": { // REVIEW R200: the user opens the list's settings while the one in use is asked
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 0);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(95_000);
                screenPaused();
                at(130_000);
                expect(ConnectionsManager.checks.equals(Arrays.asList("p0")), "it failed: nothing more is asked while nobody looks " + ConnectionsManager.checks);
                screenResumed();
                at(200_000);
                expect(new HashSet<>(ConnectionsManager.checks).size() == 8 && fastest(all) == all.get(1), "back: those on screen are asked, and as they answer, no others (" + new HashSet<>(ConnectionsManager.checks).size() + " proxies asked)");
                break;
            }
            case "covered-while-they-fail": { // REVIEW R200: the same a little later, and none of those on screen works
                final List<SharedConfig.ProxyInfo> all = working(100, 5 * 60_000L);
                blocked(0, 99);
                net("p60", 500, 260);
                state(60_000, P);
                at(90_000);
                screen(all, 8);
                at(105_000);
                screenPaused();
                at(115_000);
                final int before = ConnectionsManager.checks.size();
                expect(before == 8, "the eight on screen have failed (" + before + " checks)");
                screenResumed();
                while (all.get(60).availableCheckTime < 90_000 && AndroidUtilities.now < 1_000_000) at(AndroidUtilities.now + 100);
                expect(fastest(all) == all.get(60) && AndroidUtilities.now <= 260_000, "back: the rest of the list is asked, and it is found (" + (AndroidUtilities.now - 115_000) / 1000 + " s)");
                break;
            }
            case "a-screen-over-the-screen": { // REVIEW R200: a link opened a second proxy screen over the first, and it closes
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                blocked(0, 0);
                screen(all, 8);                          // their results are old: all of them are asked
                at(1_000);
                final Object second = new Object();
                sch.requestSweep(new ArrayList<>(SharedConfig.proxyList));
                sch.onScreenResumed(second);
                screenPaused();                          // the first one is covered
                at(1_500);
                screenResumed();                         // as ActionBarLayout does it: the first one is resumed,
                sch.onScreenPaused(second);              // then the second one is paused and destroyed
                sch.onScreenClosed();
                at(60_000);
                expect(new HashSet<>(ConnectionsManager.checks).size() == 100, "the first one's checks go on (" + new HashSet<>(ConnectionsManager.checks).size() + " of 100)");
                final int before = ConnectionsManager.checks.size();
                state(60_000, P);
                at(70_100);
                expect(ConnectionsManager.checks.size() == before + 1, "and it is still the one that asks for the proxy in use");
                break;
            }
            case "back-in-the-app-connected": { // REVIEW R200
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                state(60_000, P);
                state(62_000, C);
                at(65_000);
                resume();
                at(200_000);
                expect(ConnectionsManager.checks.isEmpty(), "nothing to ask " + ConnectionsManager.checks);
                break;
            }
            case "a-held-connection-outweighs-a-failure": { // REVIEW R200: one lost answer, while Telegram is connected through it
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                at(5_000);                                                // what the screen asks by itself has its answers (R250)
                seq("p0", -1, 200);
                at(60_000);
                ProxyCheckScheduler.getInstance().checkNow(all.get(0), null);
                boolean same = true;
                for (long t = 60_000; t < 80_000; t += 100) { at(t); same &= fastest(all) == all.get(0); }
                expect(same && countChecks(all.get(0)) == 2, "\"Connected to the fastest\" all along; its second try answers");
                expect(ConnectionsManager.checks.size() == 2, "and nobody else is asked " + ConnectionsManager.checks);
                break;
            }
            case "the-look-and-auto-switch": { // REVIEW R200: Auto-switch is on, 10 s, and the screen is open
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                screen(all, 8);
                rowsNow(all.subList(20, 28));                             // not the ones that auto-switch asks first
                blocked(0, 0);
                state(60_000, P);
                final long t = untilSwitched(all.get(0), 60_000);
                expect(t > 0 && t <= 21_000, "it switches as without the screen (after " + t / 1000.0 + " s)");
                state(AndroidUtilities.now + 1_000, C);
                at(300_000);
                expect(countChecks(all.get(0)) == 2, "the dead one was asked once, for both, and had its second try for the screen (" + countChecks(all.get(0)) + ")");
                long rowChecks = 0;
                for (SharedConfig.ProxyInfo p : all.subList(20, 28)) rowChecks += countChecks(p);
                expect(rowChecks == 0 && ConnectionsManager.checks.size() <= 11, "and the rows on screen not at all (" + rowChecks + " times; " + ConnectionsManager.checks.size() + " checks: the round's)");
                break;
            }
            case "the-screen-closes-in-time": { // REVIEW R200
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                screen(all, 8);
                state(60_000, P);
                at(65_000);
                closeScreen();
                at(300_000);
                expect(ConnectionsManager.checks.isEmpty(), "nobody looks: nothing is asked " + ConnectionsManager.checks);
                break;
            }
            case "the-screen-closes-in-the-middle": { // REVIEW R200: while those on screen are asked, and all of them are dead
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                blocked(0, 29);
                screen(all, 8);
                state(60_000, P);
                at(85_000);
                final int before = ConnectionsManager.checks.size();
                closeScreen();
                at(300_000);
                expect(before == 8 && ConnectionsManager.checks.size() == before && countLog("does the network work") == 0,
                        "nothing is asked any more, neither the others nor whether the network works (" + (ConnectionsManager.checks.size() - before) + ")");
                break;
            }
            case "one-web-proxy-per-look": { // REVIEW R192: Telegram checks WEB proxies one after another, up to 30 s each
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    all.add(new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w" + i, 443, SECRET, true)));
                    net("w" + i, 10_000, -1);
                }
                seed(all, metas());
                start(proxy("other"), false);
                state(0, P);
                SharedConfig.proxyRotationEnabled = false;
                sweep(new ArrayList<>(all));
                at(39_900);
                final int before = ConnectionsManager.checks.size();
                expect(before == 4, "the four are checked one at a time");
                at(200_000);
                final long looks = countLog("does the network work");
                expect(looks >= 4 && ConnectionsManager.checks.size() - before == looks, "each look asks one of them (" + looks + " looks, " + (ConnectionsManager.checks.size() - before) + " checks)");
                break;
            }
            case "auto-switch-failures-on-the-screen": { // REVIEW R192: a young failure of auto-switch's is confirmed, not only shown
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 320));
                for (String h : new String[]{"a", "b", "c"}) net(h, 10_000, -1);
                start(a, false);
                state(0, P);                             // the network stalls: auto-switch checks all three, all fail
                at(24_000);
                for (String h : new String[]{"a", "b", "c"}) net(h, 1_000, 300);
                state(25_000, C);
                at(30_000);
                expect(!b.available && meta(b).failStreak == 0, "b shows as Unavailable, not stored");
                sweep(new ArrayList<>(Arrays.asList(a, b, c))); // the user opens the screen
                at(40_000);
                expect(b.available && c.available, "connected: they are checked again at once, not only when the screen asks a minute later (" + b.available + ", " + c.available + ")");
                // The screen asks while auto-switch checks the proxy again: that check tells, and no other one follows it.
                net("b", 10_000, -1);
                state(50_000, P);
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                SharedConfig.proxyRotationEnabled = false;
                sch.request(b, org.telegram.utils.proxy.lists.CheckQueue.Priority.FAILOVER, true);
                at(60_500);
                net("b", 3_000, 310);
                final long before = countChecks(b);
                sch.request(b, org.telegram.utils.proxy.lists.CheckQueue.Priority.FAILOVER, true);
                sch.request(b, org.telegram.utils.proxy.lists.CheckQueue.Priority.VISIBLE, false);
                at(63_600);
                net("b", 1_000, -1);
                at(90_000);
                expect(countChecks(b) == before + 1 && b.available && meta(b).failStreak == 0, "an answer meanwhile is the end of it (" + (countChecks(b) - before) + " checks)");
                break;
            }
            case "network-outage-no-marks": { // round 12: the network stalls 40 s (the phone says it is up): every check fails
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d");
                seed(Arrays.asList(a, b, c, d), metas(b, 300_000, 300, c, 300_000, 320, d, 300_000, 340));
                for (String h : new String[]{"a", "b", "c", "d"}) net(h, 10_000, -1);
                start(a, false);
                for (SharedConfig.ProxyInfo p : Arrays.asList(b, c, d)) { p.available = true; p.ping = 300; }
                state(0, P);
                at(39_000);
                for (String h : new String[]{"a", "b", "c", "d"}) net(h, 1_000, 300);
                state(40_000, C);
                at(60_000);
                expect(SharedConfig.currentProxy == a, "no switch: nothing answered during the outage");
                for (SharedConfig.ProxyInfo p : Arrays.asList(b, c, d)) {
                    expect(meta(p) != null && meta(p).failStreak == 0 && meta(p).lastOkAt == meta(p).lastCheckAt,
                            p + ": not stored as failed (auto-switch's checks during the outage)");
                }
                // The proxy screen opens a minute later: those failures are checked again, and the proxies show as they are.
                at(110_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(112_000);
                for (SharedConfig.ProxyInfo p : Arrays.asList(b, c, d)) {
                    expect(p.available && meta(p).failStreak == 0, p + ": checked again on the screen, Available");
                }
                break;
            }
            case "unstable-proxy-replaced": { // round 12: a answers its checks but its connection drops every 20 s
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 300, b, 60_000, 320));
                net("a", 1_000, 300);
                net("b", 1_000, 320);
                start(a, false);
                state(0, C);
                for (int i = 0; i < 15; i++) {
                    final long t = 20_000L * i + 10_000;
                    AndroidUtilities.runOnUIThread(() -> { if (SharedConfig.currentProxy == a) { setState(P); reconnectIn(5_000); } }, t);
                }
                at(120_000);
                expect(SharedConfig.currentProxy == b, "the unstable proxy was replaced within 2 minutes");
                at(300_000);
                expect(ConnectionsManager.sets == 1, "one switch: b holds (switches: " + ConnectionsManager.sets + ")");
                break;
            }
            case "fast-but-keeps-dropping": { // R239: a has the best ping and drops every 8 s in use; "Prefer the fastest" is on
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 60_000, 100, b, 60_000, 400, c, 60_000, 500));
                net("a", 100, 100);
                net("b", 400, 400);
                net("c", 500, 500);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                final long[] on = {0};
                for (int i = 0; i < 1800; i++) { // half an hour, second by second
                    final long t = i * 1_000L + 500;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (SharedConfig.currentProxy == a) {
                            on[0]++;
                            if (on[0] % 8 == 0) { setState(P); reconnectIn(1_000); }
                        }
                    }, t);
                }
                for (int i = 0; i < 10; i++) { // the proxy screen every 3 minutes
                    at(i * 180_000L + 1_000);
                    ageWallClock(180_000L);
                    sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                }
                at(1_800_000);
                expect(SharedConfig.currentProxy == b, "in the end the next fastest is in use");
                expect(on[0] <= 150, "seconds spent on the proxy that keeps dropping: " + on[0]);
                expect(ConnectionsManager.sets <= 2, "switches: " + ConnectionsManager.sets);
                expect(countChecks(a) <= 3, "checks of the one that keeps dropping: " + countChecks(a)); // it is no candidate, so it is not asked for that
                expect(ProxyCheckScheduler.getInstance().fastestOf(SharedConfig.proxyList) == b, "\"Connect to the fastest\" means the one that holds");
                break;
            }
            case "all-of-them-drop": { // R239: the network itself is bad, every connection drops; it must not end in a circle
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 60_000, 100, b, 60_000, 400, c, 60_000, 500));
                net("a", 100, 100);
                net("b", 400, 400);
                net("c", 500, 500);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                for (int i = 0; i < 3600; i += 8) AndroidUtilities.runOnUIThread(() -> { setState(P); reconnectIn(1_000); }, i * 1_000L + 500);
                at(3_600_000);
                expect(ConnectionsManager.sets <= 4, "an hour, switches: " + ConnectionsManager.sets + " (6 without the rule that a dropping one is no way out)");
                expect(ProxyCheckScheduler.getInstance().fastestOf(SharedConfig.proxyList) != null, "\"Connect to the fastest\" still leads somewhere");
                break;
            }
            case "the-only-other-one-drops": { // R239: a dies; b answers but dropped before: better than none. And the user's own choice clears it
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 100, b, 60_000, 300));
                net("a", 100, 100);
                net("b", 300, 300);
                start(b, false);
                state(0, C);
                for (int i = 0; i < 3; i++) AndroidUtilities.runOnUIThread(() -> { if (SharedConfig.currentProxy == b) { setState(P); reconnectIn(1_000); } }, 12_000L + i * 12_000L);
                at(70_000);
                expect(SharedConfig.currentProxy == a && ProxyCheckScheduler.getInstance().isDropping(b), "b was left, and is remembered");
                net("a", 10_000, -1);
                state(90_000, P);
                at(160_000);
                expect(SharedConfig.currentProxy == b, "nobody else answers: b after all");
                userSelects(200_000, a);
                userSelects(201_000, b);
                at(202_000);
                expect(!ProxyCheckScheduler.getInstance().isDropping(b), "the user has chosen it: it gets another chance");
                break;
            }
            case "connected-through-one-that-drops": { // R239: for the moment it holds, and its ping is the best
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 100, b, 60_000, 300));
                a.available = b.available = true;
                a.ping = 100;
                b.ping = 300;
                start(a, false);
                state(0, C);
                at(1_000);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                expect(sch.fastestOf(SharedConfig.proxyList) == a, "\"Connected to the fastest\"");
                sch.noteDropping(a);
                expect(sch.fastestOf(SharedConfig.proxyList) == b, "not any more: the row leads to one that holds");
                break;
            }
            case "dropping-ones-are-asked-last": { // R239: auto-switch: they answer, and nobody wants them while another does
                final List<SharedConfig.ProxyInfo> all = working(30, 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                SharedConfig.proxyRotationTimeout = 0;
                state(0, C);
                for (int i = 1; i <= 3; i++) ProxyCheckScheduler.getInstance().noteDropping(all.get(i));
                blocked(0, 0);
                state(300_000, P);
                at(330_000);
                expect(SharedConfig.currentProxy == all.get(4), "the fastest of the others is in use (" + SharedConfig.currentProxy + ")");
                expect(!ConnectionsManager.checks.contains("p1") && !ConnectionsManager.checks.contains("p2") && !ConnectionsManager.checks.contains("p3"), "and those were not even asked " + ConnectionsManager.checks);
                break;
            }
            case "dropping-on-one-network": { // R239: what was learned on mobile data says nothing about Wi-Fi, and half an hour later nothing at all
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(a, 60_000, 100, b, 60_000, 300));
                net("a", 100, 100);
                net("b", 300, 300);
                start(b, false);
                ProxyCheckScheduler.getInstance().noteDropping(a);
                expect(ProxyCheckScheduler.getInstance().isDropping(a) && !ProxyCheckScheduler.getInstance().isDropping(b), "a");
                final int before = ApplicationLoader.networkType;
                ApplicationLoader.networkType = before + 1;
                expect(!ProxyCheckScheduler.getInstance().isDropping(a), "another network");
                ApplicationLoader.networkType = before;
                expect(ProxyCheckScheduler.getInstance().isDropping(a), "back again");
                at(29 * 60_000L);
                expect(ProxyCheckScheduler.getInstance().isDropping(a), "29 minutes");
                at(30 * 60_000L + 1_000);
                expect(!ProxyCheckScheduler.getInstance().isDropping(a), "30 minutes");
                break;
            }
            case "faster-no-ping-pong": { // round 12: two proxies whose pings swap at every sweep; "Switch to the fastest" on
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas());
                seq("a", 200, 420);
                seq("b", 420, 200);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                for (int i = 0; i < 10; i++) { // the proxy screen opened every 3 minutes, 30 minutes long
                    at(i * 180_000L);
                    ageWallClock(180_000L);
                    sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                    at(i * 180_000L + 5_000);
                }
                expect(ConnectionsManager.sets <= 1, "at most one switch in 30 minutes (switches: " + ConnectionsManager.sets + ")");
                break;
            }
            case "second-try-saves-a-working-proxy": { // round 12: one lost answer does not make a working proxy Unavailable
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 20 * 60_000, 300, c, 20 * 60_000, 250));
                seq("b", -1, 280);                       // b: its first answer is lost, then it answers
                net("c", 1_000, 250);
                start(a, false);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(1_600);
                expect(b.checking && !ProxyCheckScheduler.getInstance().isIdle(), "b failed once: still Checking, a second try comes");
                expect(meta(b).failStreak == 0, "that failure is not stored");
                at(8_100);
                expect(b.available && b.ping == 280 && meta(b).failStreak == 0, "second try 5 s later (c answered meanwhile): Available");
                expect(countChecks(b) == 2 && countLog("second try") >= 1, "b checked twice");
                break;
            }
            case "second-try-waits-for-the-network": { // round 12: the second try waits until the network shows it works
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 20 * 60_000, 300));
                net("b", 1_000, -1);
                start(a, false);
                state(0, P);                             // Telegram is not connected; nothing else answers
                SharedConfig.proxyRotationEnabled = false;
                sweep(new java.util.ArrayList<>(Arrays.asList(b)));
                at(15_000);
                expect(b.checking, "no sign of a network: the second try waits (b stays Checking)");
                at(30_000);
                expect(!b.checking && !b.available && meta(b).failStreak == 0, "still none (R192): b shows its failure, which is not stored");
                net("b", 1_000, 320);
                state(31_000, C);                        // connected again
                at(33_000);
                expect(b.available && meta(b).failStreak == 0, "connected: the second try went, b answered");
                break;
            }
            case "dead-proxy-fails-twice": { // round 12: a proxy that fails both tries is Unavailable, and stored so
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 20 * 60_000, 300, c, 20 * 60_000, 250));
                net("b", 1_000, -1);
                net("c", 1_000, 250);
                start(a, false);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(8_000);
                expect(!b.available && !b.checking && meta(b).failStreak == 0, "two failures, with c answering between: Unavailable");
                at(18_000);
                expect(!b.available && !b.checking && meta(b).failStreak == 1, "and stored, once Telegram has stayed connected for a while (R244)");
                // Known to fail now: the next check that fails counts at once (no second try).
                ageWallClock(16 * 60_000);
                at(30_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(42_000);
                expect(meta(b).failStreak == 2 && countChecks(b) == 3, "known to fail: one check");
                break;
            }
            case "screens-reuse-results-15-minutes": { // round 12: leaving the screen and coming back checks nothing again
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas());
                start(a, false);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(3_000);
                final int first = ConnectionsManager.checks.size();
                expect(first == 3, "first visit: all 3 checked");
                closeScreen();                // the screen closed
                ageWallClock(5 * 60_000);
                at(60_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                for (SharedConfig.ProxyInfo p : Arrays.asList(a, b, c)) sch.request(p, org.telegram.utils.proxy.lists.CheckQueue.Priority.VISIBLE, false);
                at(63_000);
                expect(ConnectionsManager.checks.size() == first, "back 5 minutes later: nothing checked again");
                closeScreen();
                ageWallClock(11 * 60_000);
                at(120_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(123_000);
                expect(ConnectionsManager.checks.size() == first + 3, "16 minutes after the checks: all checked again");
                sch.recheck(new java.util.ArrayList<>(SharedConfig.proxyList), rows);
                at(126_000);
                expect(ConnectionsManager.checks.size() == first + 6, "Update: checked again at once");
                break;
            }
            case "a-long-visit-rechecks-stale-proxies": { // R181: a new sweep window still sees every proxy's age (screen kept open)
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas());
                start(a, false);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                at(1_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(5_000);
                final int first = ConnectionsManager.checks.size();
                expect(first == 3, "the visit starts: all 3 checked (" + first + ")");
                ageWallClock(16 * 60_000);                   // the screen stays open; the results grow old
                at(80_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));   // the rows change, a new window
                at(85_000);
                expect(ConnectionsManager.checks.size() == first + 3, "16 minutes on: all 3 checked again (" + (ConnectionsManager.checks.size() - first) + ")");
                break;
            }
            case "a-list-in-its-sources-order": { // REVIEW R219: "List order", after an update that moves and inserts, and after Undo
                SimHttp.serve("https://example.com/list.txt", links("a", "b", "c", "d"));
                final SharedConfig.ProxyInfo inUse = proxy("a");
                seed(Collections.singletonList(inUse), metas());
                start(inUse, false);
                final ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                l.lastUpdatedAt = REAL0 - 60_000;
                ProxyListsController.getInstance().updateList("L1", true);
                at(1_000);
                expect(order("L1").equals("a b c d"), "as in the source: " + order("L1"));
                SimHttp.serve("https://example.com/list.txt", links("d", "new", "a", "c"));
                lastUserUpdate("L1", 60_000);
                ProxyListsController.getInstance().updateList("L1", true);
                at(2_000);
                expect(order("L1").equals("d new a c"), "what is new is where the source has it, and what has moved has moved: " + order("L1"));
                final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(ProxyListsController.members("L1").get(1));
                expect(order("L1").equals("d a c"), "deleted: " + order("L1"));
                ProxyListsController.undoDelete(d);
                expect(order("L1").equals("d new a c"), "Undo puts it back in its place: " + order("L1"));
                final ListsState.ListInfo mine = ProxyListsController.createManualList("Mine");
                ProxyListsController.addToList(Arrays.asList(ProxyListsController.members("L1").get(3), ProxyListsController.members("L1").get(0)), mine.id);
                expect(order(mine.id).equals("c d"), "a list without a source keeps the order in which they were added: " + order(mine.id));
                break;
            }
            case "a-new-link-while-the-list-updates": { // REVIEW R187: the old download's late answer is not the new one's end
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());                // L1 was never updated: due at the app's start
                start(x, false);
                final ProxyListsController c = ProxyListsController.getInstance();
                String fresh = "https://example.com/new.txt";
                SimHttp.serve("https://example.com/list.txt", twoProxies("#profile-title: Old\n"));
                SimHttp.serve(fresh, twoProxies("#profile-title: New\n"));
                DispatchQueue.delayMs.put("proxyListsQueue", 2_000L);      // the background refresh answers after 2 s
                DispatchQueue.delayMs.put("proxyListsUserQueue", 20_000L); // the new link's download takes 20 s (a slow link)
                c.onAppResumed();
                at(1_000);
                expect(c.isUpdating("L1"), "the list refreshes in the background");
                ProxyListsController.saveListSettings("L1", "Mine", fresh, true, 0, true);
                at(10_000);
                expect(c.isUpdating("L1"), "9 s after the new link was saved its download still runs, and the card says so");
                DispatchQueue.posted.clear();
                c.onAppResumed();                                // the schedule is looked at (as when another list finishes)
                expect(DispatchQueue.posted.isEmpty(), "and the schedule starts no second download over it (" + DispatchQueue.posted + ")");
                at(40_000);
                expect(!c.isUpdating("L1") && SimHttp.requested.equals(Arrays.asList(fresh)),
                        "one request in all, for the new link (" + SimHttp.requested + ")");
                expect(ProxyListsStore.membersOf("L1").size() == 2, "and its proxies are there (" + ProxyListsStore.membersOf("L1").size() + ")");
                // The same while an update that the user asked for runs.
                final String third = "https://example.com/third.txt";
                SimHttp.serve(third, twoProxies("#profile-title: Third\n"));
                lastUserUpdate("L1", 12_000);
                expect(c.updateList("L1", true), "the user updates the list, on a slow link");
                at(45_000);
                ProxyListsController.saveListSettings("L1", "Mine", third, true, 0, true);
                at(80_000);
                expect(!c.isUpdating("L1") && SimHttp.requested.equals(Arrays.asList(fresh, third)),
                        "and saves another link meanwhile: that one is downloaded, the update before it is stopped (" + SimHttp.requested + ")");
                break;
            }
            case "update-now-during-a-refresh": { // R196: on a blocked network the list's refresh takes minutes, or waits for other lists'
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());                // L1 was never updated: due at the app's start
                start(x, false);
                final ProxyListsController c = ProxyListsController.getInstance();
                final List<String> said = bulletins();
                SimHttp.serve("https://example.com/list.txt", twoProxies("#profile-title: L1\n"));
                DispatchQueue.delayMs.put("proxyListsQueue", 50_000L);
                DispatchQueue.delayMs.put("proxyListsUserQueue", 15_000L);
                c.onAppResumed();
                at(5_000);
                c.onAppResumed();                                // the schedule is looked at again meanwhile
                expect(c.isUpdating("L1") && DispatchQueue.posted.size() == 1, "its refresh runs, once, nobody asked for it");
                ProxyListsController.updateNow("L1");
                at(6_000);
                expect(said.isEmpty(), "the user taps Update, and is not told that one runs already (" + said + ")");
                at(17_000);
                lastUserUpdate("L1", 12_000);
                ProxyListsController.updateNow("L1");           // "Update now" in the list's settings, while the user's own runs
                at(18_000);
                expect(said.equals(Arrays.asList("ProxyListUpdateBusy")), "a second tap is told so (" + said + ")");
                at(21_000);
                expect(said.size() == 2 && said.get(1).startsWith("ProxyListUpdated"), "and does not start it again: 15 s after the first tap the user knows what it brought (" + said + ")");
                expect(ProxyListsStore.membersOf("L1").size() == 2, "and has it (" + ProxyListsStore.membersOf("L1").size() + ")");
                at(80_000);
                expect(said.size() == 2 && SimHttp.requested.size() == 1 && !c.isUpdating("L1"), "the refresh was stopped, and says nothing later (" + SimHttp.requested.size() + " requests)");
                ProxyListsStore.get().list("L1").lastUpdatedAt = 0;
                lastUserUpdate("L1", 5_000);
                c.onAppResumed();                                // another refresh, right after the user's own update
                ProxyListsController.updateNow("L1");
                at(81_000);
                expect(c.isUpdating("L1") && said.size() == 3 && said.get(2).startsWith("ProxyListUpToDate"), "tapped again within 10 s: the last result stands, whatever runs (" + said + ")");
                break;
            }
            case "an-outage-right-after-a-sweep": { // REVIEW R193: results from before the outage do not show that anything works now
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 20_000, 280, b, 20_000, 300, c, 20_000, 320)); // checked 20 s ago, all fine
                for (String h : new String[]{"a", "b", "c"}) net(h, 10_000, -1);  // the phone says it has a network, but nothing gets through
                start(a, false);
                state(0, P);
                at(69_000);
                expect(SharedConfig.currentProxy == a, "no switch while nothing answers");
                for (String h : new String[]{"a", "b", "c"}) net(h, 500, 300);
                state(70_000, C);
                at(130_000);
                expect(SharedConfig.currentProxy == a, "and it is still the user's proxy when the network is back");
                break;
            }
            case "the-network-is-back-without-the-proxy-in-use":     // REVIEW R194: and nothing tells: the state stays "connecting"
            case "the-same-without-the-engine": {
                AppGlobalConfig.engine = !name.endsWith("engine");
                List<SharedConfig.ProxyInfo> all = blackout(100);
                state(0, P);                             // a total block: the first round asks all of them
                at(600_000);
                expect(SharedConfig.currentProxy == all.get(0), "ten minutes of nothing: no switch");
                final int before = ConnectionsManager.checks.size();
                at(1_200_000);
                final int asked = ConnectionsManager.checks.size() - before;
                expect(asked >= 60 && asked <= 100, "ten minutes more: it goes on looking, with few checks, 9 at a time (" + asked + ")");
                for (int i = 1; i < 100; i++) net("p" + i, 500, 200 + i); // all work again but the one in use
                final long found = untilSwitched(all.get(0), 720_000);
                expect(found > 0 && found <= 90_000, "the others work again: auto-switch is on one of them within 90 s (" + (found == 0 ? "never, in 12 minutes" : found / 1000 + " s") + ")");
                break;
            }
            case "only-two-of-a-hundred-come-back": { // REVIEW R194: each gets its turn
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(100);
                state(0, P);
                at(600_000);
                net("p57", 500, 257);
                net("p90", 500, 290);
                final long found = untilSwitched(all.get(0), 1_200_000);
                expect(found > 0 && found <= 16 * 60_000, "one of the two is found in its turn (" + (found == 0 ? "never, in 20 minutes" : found / 1000 + " s") + ")");
                expect(SharedConfig.currentProxy == all.get(57) || SharedConfig.currentProxy == all.get(90), "and it is in use (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "a-test-ends-the-outage-at-once": { // REVIEW R194: the user tests the list and it answers: no need to wait
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(30);
                state(0, P);
                at(400_000);
                final long n = countLog("looked at again in 60 s");
                for (long t = 400_500; countLog("looked at again in 60 s") == n && t < 700_000; t += 500) at(t);
                for (int i = 1; i < 30; i++) net("p" + i, 500, 200 + i); // now, just after a round in vain: the next is in a minute
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(all.subList(1, 30)), rows);
                final long found = untilSwitched(all.get(0), 60_000);
                expect(found > 0 && found <= 12_000, "Test All is answered: the round starts then, not a minute later (" + found / 1000 + " s)");
                break;
            }
            case "the-proxy-in-use-comes-back": { // REVIEW R194: then Telegram connects, and nobody else is asked any more
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(30);
                state(0, P);
                at(300_000);
                for (int i = 0; i < 30; i++) net("p" + i, 500, 200 + i);
                state(301_000, C);
                at(320_000);
                final int before = ConnectionsManager.checks.size();
                final long few = countLog("nothing answered so far");
                at(900_000);
                expect(SharedConfig.currentProxy == all.get(0) && ConnectionsManager.checks.size() == before, "no switch, and no more checks (" + (ConnectionsManager.checks.size() - before) + ")");
                // A minute later the proxy alone is cut: what failed in the outage is asked again, and a whole round is made.
                net("p0", 10_000, -1);
                state(960_000, P);
                at(990_000);
                expect(SharedConfig.currentProxy == all.get(1) && countLog("nothing answered so far") == few, "the next drop gets a whole round, and p1 is in use after 20 s");
                break;
            }
            case "cut-right-after-an-outage": { // REVIEW R194: failures from the outage said that nobody was there
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(8);
                state(0, P);
                at(24_000);                              // the round at 10 s: all have failed by 23 s
                for (int i = 1; i < 8; i++) net("p" + i, 500, 200 + i);
                net("p0", 500, 200);
                state(25_000, C);
                at(40_000);
                net("p0", 10_000, -1);                   // now the proxy in use is cut
                state(41_000, P);
                at(61_200);
                expect(SharedConfig.currentProxy == all.get(1), "the others are asked again, not taken for dead: switched to p1 at 61 s (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "an-outage-in-the-background": { // REVIEW R194: no looks there; back in front, the proxy gets its timeout
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(30);
                state(0, P);
                for (long t = 60_000; countLog("looked at again in 10 s") == 0 && t < 200_000; t += 500) at(t); // the timer of a later look runs
                ApplicationLoader.mainInterfacePaused = true;
                ProxyListsController.getInstance().onAppPaused();
                final int before = ConnectionsManager.checks.size();
                at(2_000_000);
                expect(before > 0 && ConnectionsManager.checks.size() == before, "half an hour in the background: no check (" + (ConnectionsManager.checks.size() - before) + ")");
                for (int i = 1; i < 30; i++) net("p" + i, 500, 200 + i);
                ProxyListsController.getInstance().onAppResumed(); // LaunchActivity.onResume, in this order
                ApplicationLoader.mainInterfacePaused = false;
                final long found = untilSwitched(all.get(0), 120_000);
                expect(found > 0 && found <= 21_000, "back in front: 10 s of timeout and 10 s for the check, though the state has not changed (" + found / 1000 + " s)");
                break;
            }
            case "auto-switch-turned-on-while-down": { // REVIEW R194: no change of the state follows, and it did nothing
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas());
                net("a", 10_000, -1);
                net("b", 500, 300);
                start(a, false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                at(60_000);
                expect(ConnectionsManager.checks.isEmpty(), "Auto-switch is off");
                SharedConfig.proxyRotationEnabled = true;    // the switch on the screen, 10 s
                ProxyRotationController.onSettingsChanged();
                at(75_000);
                SharedConfig.proxyRotationTimeout = 0;       // and its timeout: 5 s, from now
                ProxyRotationController.onSettingsChanged();
                at(79_900);
                expect(SharedConfig.currentProxy == a, "a is being checked since 70 s");
                at(80_100);
                expect(SharedConfig.currentProxy == b, "switched at 80 s, 20 s after it was turned on");
                break;
            }
            case "a-shorter-timeout-while-down": { // the timer that runs gets the new timeout; and off means off
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas());
                net("a", 10_000, -1);
                net("b", 500, 300);
                start(a, false);
                SharedConfig.proxyRotationTimeout = 4;   // 60 s
                state(0, P);
                at(10_000);
                SharedConfig.proxyRotationTimeout = 0;   // 5 s
                ProxyRotationController.onSettingsChanged();
                at(15_100);
                expect(countChecks(a) == 1, "5 s from now, not 60 s from the drop");
                SharedConfig.proxyRotationEnabled = false;
                ProxyRotationController.onSettingsChanged();
                expect(countLog("round ended: auto-switch or proxy turned off") == 1, "turned off: the round ends at once");
                at(300_000);
                expect(SharedConfig.currentProxy == a && countChecks(a) == 1, "and nothing more happens");
                break;
            }
            case "a-list-added-while-down": { // REVIEW R194: the only proxy is down, and a list link brings a hundred
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a");
                seed(new ArrayList<>(), metas());
                final ListsState.ListInfo list = ProxyListsStore.get().list("L1");
                ProxyListsStore.get().lists.remove(list);           // no list yet, so none that could bring anybody (R195)
                net("a", 10_000, -1);
                start(a, false);
                state(0, P);
                at(60_000);
                expect(ConnectionsManager.checks.isEmpty() && countLog("auto-switch") == 0, "one proxy: there is nowhere to go");
                ProxyListsStore.get().lists.add(list);
                for (int i = 0; i < 20; i++) {
                    final SharedConfig.ProxyInfo n = proxy("n" + i);
                    net("n" + i, 500, 200 + i);
                    final ListsState.Membership m = new ListsState.Membership();
                    m.proxyId = id(n);
                    m.listId = "L1";
                    m.position = i;
                    ProxyListsStore.get().memberships.add(m);
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyListsUpdated, "list");
                final long found = untilSwitched(a, 60_000);
                expect(found > 0 && found <= 21_000, "the list is there: 10 s of timeout and 10 s for the check (" + found / 1000 + " s)");
                break;
            }
            case "the-list-is-dead-but-another-works": { // REVIEW R202: a whole list is blocked, and the user has one more
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo inUse = blackout(100).get(0);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                secondDeadList(20, 20 * 60_000L).autoUpdate = false;
                for (int i = 0; i < 20; i++) net("q" + i, 500, 300 + i);
                ProxyListsController.getInstance().onAppResumed();
                state(0, P);
                final long found = untilSwitched(inUse, 1_800_000);
                expect(found > 0 && found <= 28_500, "the other list's best are asked right after this list's best, not after its hundred ("
                        + (found == 0 ? "never" : "after " + found / 1000 + " s") + ")");
                int asked = 0;
                for (String host : new HashSet<>(ConnectionsManager.checks)) if (host.startsWith("q")) asked++;
                expect(asked > 0 && asked <= 8, "eight of them at most, and nobody more once one has answered (" + asked + ")");
                break;
            }
            case "its-own-list-comes-first": { // REVIEW R202: one of the list's best eight works, slower than the other list's
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo inUse = blackout(100).get(0);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                net("p5", 500, 900);
                secondDeadList(20, 20 * 60_000L).autoUpdate = false;
                for (int i = 0; i < 20; i++) net("q" + i, 500, 100 + i);
                ProxyListsController.getInstance().onAppResumed();
                state(0, P);
                untilSwitched(inUse, 1_800_000);
                expect(SharedConfig.currentProxy.settings.getAddress().equals("p5"), "it stays in its list (" + SharedConfig.currentProxy.settings.getAddress() + ")");
                for (String host : ConnectionsManager.checks) if (host.startsWith("q")) { expect(false, "nobody else was asked (" + host + ")"); break; }
                break;
            }
            default:
                return false;
        }
        return true;
    }

    /** The lists themselves: their updates, links, cards and owners. */
    static boolean lists(String name) throws Exception {
        switch (name) {
            case "the-list-in-front-goes-first": { // REVIEW R203: a hundred dead ones in another list, and the user looks at this one
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> mine = twoLists();
                shownList = "L2";
                screen(mine, 10);
                final long[] t = doneAfter(mine, 10, 600_000);
                expect(t[0] <= 2_000, "its rows on screen have their results at once (after " + t[0] / 1000.0 + " s)");
                expect(t[1] > 0 && t[1] <= 15_000 && mine.stream().allMatch(i -> ProxyCheckScheduler.getInstance().resultCount(i) > 0),
                        "all of it has answered, so its rows are put in order, while the other list is still being checked (after " + t[1] / 1000.0 + " s)");
                expect(!ProxyCheckScheduler.getInstance().isChecking(mine) && !ProxyCheckScheduler.getInstance().isIdle(), "so they do not wait for that one");
                at(600_000);
                expect(new HashSet<>(ConnectionsManager.checks).size() == 200 && ProxyCheckScheduler.getInstance().isIdle(), "which has its turn after it");
                break;
            }
            case "the-screen-opens": { // REVIEW R206: thirty have been blocked since; the rows on screen are drawn a moment after the screen has asked for all
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L), top = new ArrayList<>(all.subList(60, 70));
                blocked(0, 30);
                blocked(60, 60);                                       // and the first of those on screen
                SharedConfig.currentProxy = top.get(3);
                state(0, C);
                screen(all, 0);
                rowsNow(top);
                final long[] t = doneAfter(top.subList(1, 10), 9, 600_000);
                expect(t[0] <= 1_500, "the rows on screen have their results at once, whatever else the list has (after " + t[0] / 1000.0 + " s)");
                // Later the user taps Update: the same rows are drawn again, and others have been blocked meanwhile.
                at(600_000);
                blocked(31, 45);
                ageWallClock(16 * 60_000L);
                ProxyCheckScheduler.getInstance().checkStale(ProxyListsController.members("L1"));
                rowsNow(top);
                while (top.subList(1, 10).stream().anyMatch(i -> i.availableCheckTime <= 600_000) && AndroidUtilities.now < 700_000) at(AndroidUtilities.now + 250);
                expect(AndroidUtilities.now <= 601_500, "so they do after an update (" + (AndroidUtilities.now - 600_000) / 1000.0 + " s)");
                break;
            }
            case "the-user-goes-to-another-tab": { // REVIEW R203: from the dead list's tab, in the middle of its checks
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> mine = twoLists();
                screen(new ArrayList<>(ProxyListsController.members("L1")), 10);
                at(5_000);
                tab("L2", mine.subList(0, 10));
                final long[] t = doneAfter(mine, 10, 600_000);
                expect(t[0] <= 7_500, "its rows on screen do not wait for the dead ones that run (REVIEW R208: their results come " + (t[0] - 5_000) / 1000.0 + " s after the tap)");
                expect(t[1] > 0 && t[1] <= 17_000, "and all of it goes before the rest of the other (" + (t[1] - 5_000) / 1000.0 + " s)");
                break;
            }
            case "the-user-scrolls-down": { // REVIEW R204: half of the hundred are dead, and 45 rows a second come on screen, one by one
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(100);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                SharedConfig.proxyRotationEnabled = false;
                for (int i = 0; i < 100; i++) if (i % 2 == 0 || i >= 90) net("p" + i, 500, 200 + i);
                state(0, C);
                screen(all, 10);
                for (int top = 1; top <= 90; top++) {
                    at(1_000 + top * 22);
                    rows = new ArrayList<>(all.subList(top, top + 10));
                    ProxyCheckScheduler.getInstance().request(all.get(top + 9), CheckQueue.Priority.VISIBLE, false);
                }
                final long there = AndroidUtilities.now;
                final long[] t = doneAfter(all.subList(90, 100), 10, 600_000);
                expect(t[0] <= there + 2_000, "at the end of the list those on screen have their results, before all that passed by, and without waiting for the dead ones that run (R208: " + (t[0] - there) / 1000.0 + " s)");
                break;
            }
            case "those-that-worked-go-first": { // REVIEW R205: six of ten were dead 20 minutes ago, and still are
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(100), good = new ArrayList<>();
                ProxyListsStore.get().list("L1").autoUpdate = false;
                SharedConfig.proxyRotationEnabled = false;
                for (int i = 0; i < 100; i++) {
                    if (i % 10 >= 6) {
                        net("p" + i, 500, 200 + i);
                        good.add(all.get(i));
                    } else if (i != 21) { // that one worked then
                        all.get(i).available = false;
                        all.get(i).ping = 0;
                        ProxyListsStore.meta(id(all.get(i)), true).failStreak = 1;
                    }
                }
                SharedConfig.currentProxy = good.get(0);
                final SharedConfig.ProxyInfo added = proxy("new"); // never asked yet
                net("new", 500, 150);
                for (int i = 15; i >= 0; i--) {                       // nor these, which are dead; all first in the list
                    final SharedConfig.ProxyInfo p = i == 0 ? added : proxy("new-dead" + i);
                    if (i > 0) net("new-dead" + i, 10_000, -1);
                    firstOf("L1", p);
                }
                state(0, C);
                screen(good, 10);
                final long[] t = doneAfter(good, 40, 600_000);
                expect(t[0] <= 4_000, "all forty that work have their new results before the dead ones take the places (" + t[0] / 1000.0 + " s)");
                at(5_000);
                expect(added.available, "then the new one");
                expect(all.stream().filter(i -> !good.contains(i) && ProxyCheckScheduler.getInstance().resultCount(i) > 0).count() == 0 && !ProxyCheckScheduler.getInstance().isIdle(), "and those that were dead come last");
                for (String what : new String[]{"Test All", "Update, 16 minutes later"}) {
                    while (!ProxyCheckScheduler.getInstance().isIdle() && AndroidUtilities.now < 2_000_000) at(AndroidUtilities.now + 250);
                    for (int i = 1; i <= 15; i++) {                   // the list has just brought more of them
                        final String host = "late-" + what.charAt(0) + i;
                        final SharedConfig.ProxyInfo p = proxy(host);
                        net(host, 10_000, -1);
                        firstOf("L1", p);
                    }
                    ProxyCheckScheduler.getInstance().onListShown(shownList); // as the screen does whenever a list has changed
                    final long from = AndroidUtilities.now;
                    if (what.equals("Test All")) {
                        ProxyCheckScheduler.getInstance().recheck(ProxyListsController.members("L1"), rows);
                    } else {
                        ageWallClock(16 * 60_000L);
                        ProxyCheckScheduler.getInstance().checkStale(ProxyListsController.members("L1"));
                    }
                    while (good.stream().anyMatch(i -> i.availableCheckTime <= from) && AndroidUtilities.now < from + 600_000) at(AndroidUtilities.now + 250);
                    expect(AndroidUtilities.now - from <= 4_000, what + ": the same order (" + (AndroidUtilities.now - from) / 1000.0 + " s)");
                }
                break;
            }
            case "test-all-starts-with-the-rows-on-screen": { // REVIEW R204: the fastest on screen, anywhere in the list; six of ten were dead, and answers take 3 s
                final List<SharedConfig.ProxyInfo> all = working(100, 60_000L, true), top = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    if (i % 10 < 4) {
                        net("p" + i, 3_000, 1_000 - i);
                        if (i >= 80) top.add(0, all.get(i));
                    } else {
                        net("p" + i, 10_000, -1);
                        all.get(i).available = false;
                        all.get(i).ping = 0;
                        ProxyListsStore.meta(id(all.get(i)), true).failStreak = 1;
                    }
                }
                state(0, C);
                screen(all, 0);
                rowsNow(top);
                at(5_000);
                expect(ConnectionsManager.checks.isEmpty(), "their results are young: nothing is asked");
                ProxyCheckScheduler.getInstance().recheck(ProxyListsController.members("L1"), rows);
                while (top.stream().anyMatch(i -> i.availableCheckTime <= 5_000) && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 100);
                expect(AndroidUtilities.now <= 5_000 + 3_500, "the user taps Test All: the rows they see have their new results first (after " + (AndroidUtilities.now - 5_000) / 1000.0 + " s)");
                at(30_000);
                ProxyCheckScheduler.getInstance().recheck(ProxyListsController.members("L1"), rows);
                while (top.stream().anyMatch(i -> i.availableCheckTime <= 30_000) && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 100);
                expect(AndroidUtilities.now <= 30_000 + 20_000, "again, while the dead ones are being checked, by now fewer at once: after those that run, before all that wait (after " + (AndroidUtilities.now - 30_000) / 1000.0 + " s)");
                break;
            }
            case "test-all-during-the-first-checks": { // REVIEW R204: ten have answered, ninety have never been asked, and answers take 3 s
                final List<SharedConfig.ProxyInfo> all = working(100, 60_000L), top = new ArrayList<>(all.subList(0, 10));
                for (int i = 0; i < 100; i++) net("p" + i, 3_000, 1_000 + i);
                for (int i = 10; i < 100; i++) {
                    all.get(i).available = false;
                    all.get(i).ping = 0;
                    ProxyListsStore.get().proxies.remove(id(all.get(i)));
                }
                state(0, C);
                screen(all, 10);
                at(4_000);
                expect(!ProxyCheckScheduler.getInstance().isIdle(), "the new ones are being checked");
                ProxyCheckScheduler.getInstance().recheck(ProxyListsController.members("L1"), rows);
                while (top.stream().anyMatch(i -> i.availableCheckTime <= 4_000) && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 100);
                expect(AndroidUtilities.now <= 4_000 + 9_000, "Test All: those on screen go before the ones that wait (after " + (AndroidUtilities.now - 4_000) / 1000.0 + " s)");
                break;
            }
            case "the-one-in-use-is-in-another-list": { // REVIEW R200, R203: it dies while the user looks at a list whose proxies are nearly all dead
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> mine = twoLists();
                net("p0", 10_000, -1);
                for (int i = 0; i < 100; i++) if (i != 9) net("q" + i, 10_000, -1);
                state(60_000, P);
                at(90_000);
                shownList = "L2";
                screen(mine, 10);
                final SharedConfig.ProxyInfo inUse = SharedConfig.currentProxy;
                for (long t = 90_100; t < 400_000 && inUse.available; t += 100) at(t);
                expect(mine.get(9).available && mine.get(9).availableCheckTime > 100_000, "a row on screen has answered: the network works");
                expect(AndroidUtilities.now <= 125_000, "its second try does not wait behind the rest of the list in front (Unavailable after " + (AndroidUtilities.now - 90_000) / 1000.0 + " s)");
                break;
            }
            case "every-proxy-of-the-list-died": { // REVIEW R195: blocked since its last update, and its source has new ones
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(100, 98, 20 * 60_000L);
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 28_500, "its update brings two that work, and auto-switch is on one ("
                        + (found == 0 ? "never, in half an hour" : "after " + found / 1000 + " s: 10 of timeout, a check of the old one, and a short second look at it (R209)") + ")");
                expect(SimHttp.requested.size() == 1, "one download did it (" + SimHttp.requested.size() + ")");
                expect(ConnectionsManager.checks.size() <= 13, "the new ones were asked before the other 89 (" + ConnectionsManager.checks.size() + " checks)");
                break;
            }
            case "every-proxy-died-without-the-engine": { // the same with tgnet's own checks: four at once, 5 s each
                final List<SharedConfig.ProxyInfo> all = deadList(100, 98, 20 * 60_000L);
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 31_000, "its update brings two that work (" + (found == 0 ? "never" : "after " + found / 1000 + " s: the best eight take two turns") + ")");
                break;
            }
            case "a-list-of-one-proxy": { // R195: a channel's own proxy; its owner changes the address when it gets blocked
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(1, 0, 20 * 60_000L);
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 35_000, "there is nobody to ask, but its list is updated, and auto-switch is on the new one ("
                        + (found == 0 ? "never, in half an hour" : "after " + found / 1000 + " s") + ")");
                expect(SimHttp.requested.size() == 1, "one download did it (" + SimHttp.requested.size() + ")");
                break;
            }
            case "its-owner-changes-the-address-later": { // R195: the source still has the blocked one for 20 minutes
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(1, 0, 20 * 60_000L);
                final String fresh = SimHttp.bodies.get("https://example.com/list.txt");
                SimHttp.serve("https://example.com/list.txt", "#profile-title: L1\ntg://proxy?server=p0&port=443&secret=" + SECRET + "\n");
                final ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                for (long t = 60_000; t <= 1_200_000; t += 60_000) {
                    at(t);
                    if (l.lastUpdatedAt > 0) l.lastUpdatedAt -= 60_000L; // the wall clock moves too
                }
                expect(SimHttp.requested.size() == 2, "asked at once, and again after a quarter of an hour (" + SimHttp.requested.size() + ")");
                expect(SharedConfig.currentProxy == all.get(0), "nothing else to use so far");
                SimHttp.serve("https://example.com/list.txt", fresh);
                long found = 0;
                for (long t = 1_260_000; t <= 2_700_000 && found == 0; t += 60_000) {
                    at(t);
                    l.lastUpdatedAt -= 60_000L;
                    if (SharedConfig.currentProxy != all.get(0)) found = t - 1_200_000;
                }
                expect(found > 0 && found <= 960_000, "found within 16 minutes of the change (" + (found == 0 ? "never" : found / 60_000 + " min") + ")");
                break;
            }
            case "a-short-drop-with-one-proxy": { // R195: it is back before the timeout, so its list is left alone
                AppGlobalConfig.engine = true;
                deadList(1, 0, 20 * 60_000L);
                state(5_000, C);
                at(120_000);
                expect(SimHttp.requested.isEmpty(), "no download (" + SimHttp.requested.size() + ")");
                break;
            }
            case "an-update-runs-already": { // R195: opened after a night: its update on time is slow, and nothing answers
                AppGlobalConfig.engine = true;
                DispatchQueue.delayMs.put("proxyListsQueue", 50_000L);
                final List<SharedConfig.ProxyInfo> all = deadList(12, 10, 7 * 3_600_000L);
                expect(ProxyListsController.getInstance().isUpdating("L1"), "its update on time runs");
                ProxyListsStore.get().list("L1").lastAttemptAt -= 4 * 60_000L; // for minutes, behind other lists' downloads
                final long found = untilSwitched(all.get(0), 1_800_000);
                final int started = java.util.Collections.frequency(DispatchQueue.posted, "proxyListsQueue");
                expect(started == 1, "and it is not started again (" + started + ")");
                expect(found > 0 && found <= 85_000, "what it brings is asked at once (" + (found == 0 ? "never" : found / 1000 + " s") + ")");
                break;
            }
            case "update-now-during-an-early-update": { // R195, R196: nobody asked for that one, and it may take its minute
                AppGlobalConfig.engine = true;
                DispatchQueue.delayMs.put("proxyListsQueue", 50_000L);
                deadList(12, 10, 20 * 60_000L);
                at(25_000);
                expect(java.util.Collections.frequency(DispatchQueue.posted, "proxyListsQueue") == 1, "it runs, on a slow link");
                expect(!ProxyListsController.getInstance().isUserUpdating("L1"), "and the card's button works");
                final long[] told = {0, 0};
                final boolean started = ProxyListsController.getInstance().updateList("L1", true, (l, problem, notModified) -> { told[0]++; told[1] = problem == null ? 1 : -1; });
                expect(started, "the user taps Update: not \"an update is already running\"");
                expect(ProxyListsController.getInstance().isUserUpdating("L1"), "until its result comes there is no second one");
                at(26_000);
                int brought = 0;
                for (String id : ProxyListsStore.membersOf("L1")) if (id.contains(".example.com")) brought++;
                expect(told[0] == 1 && told[1] == 1 && brought == 2, "the user's own download is told, and brings the new ones (" + told[0] + ", " + brought + ")");
                at(120_000);
                expect(told[0] == 1 && SimHttp.requested.size() == 1 && !ProxyListsController.getInstance().isUpdating("L1"), "the early one was stopped, and says nothing later (" + SimHttp.requested.size() + " requests)");
                break;
            }
            case "a-list-with-nothing-left": { // R195: the source took every old one out; they are not asked any more
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(100, 0, 20 * 60_000L);
                net("p1.example.com", 10_000, -1);
                net("p2.example.com", 10_000, -1);
                at(100_000);
                final Set<String> old = new HashSet<>();
                for (String host : ConnectionsManager.checks) if (host.matches("p\\d+")) old.add(host);
                expect(old.size() == 9, "the 91 that its list no longer has were not asked (" + old.size() + " of the old ones were, before the update)");
                net("p2.example.com", 500, 350);
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 80_000, "one of the new ones works after all: on it after " + found / 1000 + " s");
                break;
            }
            case "the-list-comes-late": { // R195: a throttled download ends while the rest are asked, or after the round
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = deadList(12, 10, 20 * 60_000L);
                DispatchQueue.delayMs.put("proxyListsQueue", 50_000L);
                long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 85_000, "10 s of timeout, 60 s until the list is here, and one check of the old one ("
                        + (found == 0 ? "never" : found / 1000 + " s") + ")");
                break;
            }
            case "the-list-comes-after-the-round": { // R195: a hundred were asked in vain; the new two are not the 13th batch's
                AppGlobalConfig.engine = true;
                DispatchQueue.delayMs.put("proxyListsQueue", 145_000L);
                final List<SharedConfig.ProxyInfo> all = deadList(100, 98, 20 * 60_000L);
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(countLog("no working proxy") >= 2, "the round and a later look were in vain (" + countLog("no working proxy") + ")");
                expect(countLog("looked at again in 20 s") == 1, "the next look was to come 20 s after that");
                expect(found > 165_000 && found <= 177_000, "the list is here at 165 s: no waiting, and the new ones are asked first ("
                        + (found == 0 ? "never" : found / 1000 + " s") + ")");
                break;
            }
            case "the-screen-of-a-dead-list": { // R195: auto-switch is off, as by default; the user opens the proxy screen
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(100, 98, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = false;
                screen(all, 10);
                at(60_000);
                expect(SimHttp.requested.size() == 1, "the best eight failed: its list is updated (" + SimHttp.requested.size() + " downloads)");
                final long t = firstLog(" ok, ");
                expect(t > 0 && t <= 35_000, "the new ones do not wait for a hundred dead ones (" + (t == 0 ? "no answer in a minute" : "the first answers after " + t / 1000 + " s") + ")");
                break;
            }
            case "a-list-that-came-quickly-ends-the-slow-pace": { // REVIEW R198: eight dead proxies had cut the pace to 2
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(100, 98, 20 * 60_000L);
                SimHttp.serve("https://example.com/list.txt", SimHttp.bodies.get("https://example.com/list.txt") + "# " + "-".repeat(9_000) + "\n");
                SharedConfig.proxyRotationEnabled = false;
                screen(all, 10);
                at(9_000);
                expect(SimHttp.requested.isEmpty(), "the first eight are still silent");
                at(60_000);
                final long t = firstLog(" ok, ");
                expect(SimHttp.requested.size() == 1 && t > 0 && t <= 12_000, "the list came at once, so the silence was the proxies' own: the new ones are asked now, not when a dead one ends ("
                        + (t == 0 ? "no answer in a minute" : "the first answers after " + t / 100 / 10.0 + " s") + ")");
                break;
            }
            case "a-quick-list-without-news": { // REVIEW R198: it has nothing new, but it shows that the link is quick
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(100, 100, 20 * 60_000L);
                final StringBuilder same = new StringBuilder("#profile-title: L1\n# " + "-".repeat(9_000) + "\n");
                for (int i = 0; i < 100; i++) same.append("tg://proxy?server=p").append(i).append("&port=443&secret=").append(SECRET).append('\n');
                SimHttp.serve("https://example.com/list.txt", same.toString());   // 200, and exactly what it was
                SharedConfig.proxyRotationEnabled = false;
                net("p12", 500, 250);
                screen(all, 5);
                at(9_000);
                expect(SimHttp.requested.isEmpty(), "the first eight are still silent");
                at(40_000);
                final long t = firstLog(" ok, 250 ms");
                expect(SimHttp.requested.size() == 1 && t > 0 && t <= 12_000, "eight are checked at once again, not when a dead one ends (p12 answered "
                        + (t == 0 ? "not in 40 s" : "after " + t / 100 / 10.0 + " s") + ")");
                break;
            }
            case "the-screen-of-a-small-dead-list": { // R195: all it has failed, though they are no eight
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(3, 1, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = false;
                ProxyListsStore.get().list("L1").autoSwitch = false; // the screen shows it all the same
                meta(all.get(0)).lastCheckAt = meta(all.get(0)).lastOkAt = REAL0 - 5 * 60_000L; // the one in use is not even asked again
                screen(all, 3);
                at(30_000);
                expect(SimHttp.requested.size() == 1, "its list is updated (" + SimHttp.requested.size() + " downloads)");
                final long t = firstLog(" ok, ");
                expect(t > 0 && t <= 13_000, "and the new ones are checked at once (" + (t == 0 ? "no answer" : t / 1000 + " s") + ")");
                break;
            }
            case "a-row-on-screen-keeps-its-place": { // REVIEW R197: the sweep asks first, the rows on screen a moment later
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(100);  // blocked, all but one in ten
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                for (int i = 1; i < 100; i += 10) net("p" + i, 500, 210 + i);
                screen(all, 5);
                at(11_000);                                        // the first answer of p3, on screen, was lost
                expect(all.get(3).checking, "a row on screen waits for its second try");
                net("p3", 500, 230);
                at(30_500);
                expect(firstLog("check " + ProxyCheckScheduler.tag(id(all.get(20))) + " failed") > 0, "row 20, off the screen, failed a moment ago");
                net("p20", 500, 250);
                ProxyCheckScheduler.getInstance().request(all.get(20), CheckQueue.Priority.VISIBLE, false); // the user scrolls to it
                sweep(new ArrayList<>(all));  // and the screen asks for its sweep again
                at(45_000);
                expect(all.get(3).available && !all.get(3).checking, "the one on screen does not wait behind 90 rows nobody sees (" + (all.get(3).checking ? "still Checking after 45 s" : "answered") + ")");
                at(56_000);
                expect(all.get(20).available && !all.get(20).checking, "nor does the other one (" + (all.get(20).checking ? "still Checking after 25 s" : "answered") + ")");
                break;
            }
            case "check-now-on-a-running-check": { // REVIEW R197: the sweep checks the row already when the user taps Check Now
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = blackout(100);  // blocked, all but one in ten
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                for (int i = 1; i < 100; i += 10) net("p" + i, 500, 210 + i);
                sweep(new ArrayList<>(all));
                at(2_000);
                final long[] answer = {0, 0};
                ProxyCheckScheduler.getInstance().checkNow(all.get(4), ping -> { answer[0] = ping; answer[1] = AndroidUtilities.now; });
                at(10_500);
                net("p4", 500, 240);                               // its first answer was lost
                at(60_000);
                expect(answer[0] == 240 && answer[1] <= 17_000, "its second try goes at once (" + (answer[1] == 0 ? "no answer in a minute" : answer[0] + " ms after " + answer[1] / 1000 + " s") + ")");
                break;
            }
            case "one-failure-after-an-outage": { // R195: a row of failures ends with an answer
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(12, 12, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = false;
                screen(all, 5);
                at(60_000);
                expect(SimHttp.requested.size() == 1, "an outage: its list is updated (" + SimHttp.requested.size() + ")");
                for (int i = 0; i < 12; i++) net("p" + i, 2_000, 200 + i);
                net("p1.example.com", 2_000, 300);
                net("p2.example.com", 2_000, 350);
                ProxyCheckScheduler.getInstance().recheck(all, rows);   // it is over, and the user taps Test All
                at(200_000);
                int works = 0;
                for (SharedConfig.ProxyInfo p : all) if (p.available) works++;
                expect(works == 12, "then all work again (" + works + ")");
                ageWallClock(20 * 60_000L);                       // 20 minutes later the user opens the screen again
                ProxyListsStore.get().list("L1").lastUpdatedAt -= 20 * 60_000L;
                net("p1", 1_000, -1);
                closeScreen();
                sweep(new ArrayList<>(SharedConfig.proxyList));
                at(260_000);
                expect(!all.get(1).available && SimHttp.requested.size() == 1, "one refuses, the others are still asked: that is no outage (" + SimHttp.requested.size() + ")");
                break;
            }
            case "rows-on-screen-before-a-new-list": { // R195 puts new ones first only where nothing answers
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    all.add(proxy("n" + i));
                    net("n" + i, 2_000, 200 + i);
                }
                seed(all, metas());
                start(all.get(0), false);
                state(0, P);                                      // a new user, not connected yet; nobody has checked the list
                screen(all, 0);
                at(1_000);
                ProxyCheckScheduler.getInstance().request(all.get(35), CheckQueue.Priority.VISIBLE, false); // the user scrolls down
                at(3_000);
                expect(countChecks(all.get(35)) == 1 && countChecks(all.get(16)) == 0, "a row the user scrolls to does not wait for the rest of the list");
                break;
            }
            case "the-screen-while-something-works": { // R195: no update before its time
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = deadList(12, 10, 3 * 3_600_000L);
                SharedConfig.proxyRotationEnabled = false;
                for (int i = 0; i < 8; i++) net("p" + i, 9_000, -1);
                net("p3", 9_900, 400);                          // one that answers after the first seven failed, and one before the last
                net("p10", 500, 400);
                screen(all, 5);
                at(60_000);
                expect(SimHttp.requested.isEmpty(), "two of twelve answer, and the second tries of the rest fail (" + SimHttp.requested.size() + ")");
                for (int i = 0; i < 12; i++) net("p" + i, 10_000, -1);
                state(60_500, C);                                 // Telegram is connected through another one
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                at(120_000);
                expect(SimHttp.requested.isEmpty(), "Telegram is connected: nobody is stuck (" + SimHttp.requested.size() + ")");
                state(120_500, P);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                at(180_000);
                expect(SimHttp.requested.size() == 1, "not connected, and none answers any more: now it is (" + SimHttp.requested.size() + ")");
                break;
            }
            case "an-outage-leaves-no-error-on-the-list": { // R195: the network is down, so the early update fails as well
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(20, 18, 20 * 60_000L);
                final ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                SimHttp.down = true;
                at(200_000);
                expect(SimHttp.requested.size() == 1, "one try in the first three minutes (" + SimHttp.requested.size() + ")");
                expect(l.failStreak == 0 && l.lastError == null && l.lastAttemptAt == 0, "its failure is not the list's: no error, no backoff");
                expect(!ProxyListsController.getInstance().isUpdating("L1"), "and the card does not say Updating any more");
                at(900_000);
                final int tries = SimHttp.requested.size();
                expect(tries >= 4 && tries <= 5, "then again every three minutes or so (" + tries + " in 15 min)");
                SimHttp.down = false;                             // the list's host answers again, its old proxies do not
                final long found = untilSwitched(all.get(0), 1_800_000);
                expect(found > 0 && found <= 260_000, "the new ones are found (" + (found == 0 ? "never" : found / 1000 + " s") + ")");
                break;
            }
            case "no-update-before-its-time": { // R195: when it may not
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = deadList(20, 18, 14 * 60_000L);
                final ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                at(300_000);
                expect(SimHttp.requested.isEmpty(), "updated 14 min ago: its content is young");
                l.lastUpdatedAt = REAL0 - 3 * 3_600_000L;
                l.autoUpdate = false;
                at(600_000);
                expect(SimHttp.requested.isEmpty(), "its automatic updates are off");
                l.autoUpdate = true;
                l.autoSwitch = false;
                at(900_000);
                expect(SimHttp.requested.isEmpty(), "auto-switch does not use it");
                l.autoSwitch = true;
                l.retryNotBefore = REAL0 + 3_600_000L;
                at(1_200_000);
                expect(SimHttp.requested.isEmpty(), "its server asked to be left alone for an hour");
                l.retryNotBefore = 0;
                ProxyListsController.getInstance().onAppPaused();
                ProxyListsController.getInstance().updateEarly("L1");
                expect(SimHttp.requested.isEmpty() && !ProxyListsController.getInstance().isUpdating("L1"), "the app is in the background");
                ProxyListsController.getInstance().onAppResumed();
                ProxyListsController.getInstance().updateEarly("L1");
                expect(ProxyListsController.getInstance().isUpdating("L1"), "none of these: it is updated");
                break;
            }
            case "a-switch-needs-no-update": { // R195: another proxy of the list takes over, as usual
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = deadList(20, 18, 3 * 3_600_000L);
                net("p5", 1_500, 400);
                long found = untilSwitched(all.get(0), 60_000);
                expect(found > 0 && SimHttp.requested.isEmpty(), "no download (" + SimHttp.requested.size() + ")");
                state(AndroidUtilities.now + 500, C);
                // Without the engine a refused proxy fails at once, before the others can have answered.
                at(AndroidUtilities.now + 200_000);              // the failures of the round before are old
                AppGlobalConfig.engine = false;
                net("p5", 20, -1);
                net("p1", 900, 300);
                state(AndroidUtilities.now + 500, P);
                found = untilSwitched(all.get(5), 60_000);
                expect(found > 0 && SimHttp.requested.isEmpty(), "nor when the proxy in use is refused (" + SimHttp.requested.size() + ")");
                break;
            }
            case "another-network-gets-a-whole-round": { // REVIEW R194: from Wi-Fi to mobile data, or a connection that held
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = blackout(30);
                state(0, P);
                at(250_000);
                final String few = "nothing answered so far";
                expect(countLog(few) >= 2, "in the outage: a few at a time");
                ApplicationLoader.networkType = 0;
                long n = countLog(few);
                int rounds = (int) countLog("auto-switch round (");
                for (long t = 250_500; countLog("auto-switch round (") == rounds && t < 400_000; t += 500) at(t);
                expect(countLog(few) == n, "on mobile data: all of them again");
                at(600_000);
                expect(countLog(few) > n, "in vain, so a few at a time again");
                // A silenced proxy is "connected" for a moment, again and again: that is no sign of a network.
                n = countLog(few);
                rounds = (int) countLog("auto-switch round (");
                for (long t = 700_000; t < 900_000; t += 20_000) { state(t, C); state(t + 6_000, P); }
                at(930_000);
                expect(countLog("auto-switch round (") - rounds == countLog(few) - n && countLog(few) > n, "a connection that holds for 6 s changes nothing");
                // One that held for 40 s worked.
                state(1_000_000, C);
                n = countLog(few);
                rounds = (int) countLog("auto-switch round (");
                state(1_040_000, P);
                at(1_051_000);
                expect(countLog("auto-switch round (") == rounds + 1 && countLog(few) == n, "after 40 s of connection: a whole round");
                break;
            }
            case "an-unstable-proxy-in-an-outage": { // REVIEW R193: it keeps dropping, but an old result is no reason to go there
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 20_000, 300));
                for (String h : new String[]{"a", "b"}) net(h, 500, 300);
                start(a, false);
                SharedConfig.proxyRotationTimeout = 0;   // 5 s
                state(1_000, C);
                state(12_000, P);
                state(12_500, C);
                state(30_000, P);
                state(30_500, C);
                at(45_000);
                expect(SharedConfig.currentProxy == a && countChecks(b) == 0, "two drops: a answered both times");
                for (String h : new String[]{"a", "b"}) net(h, 10_000, -1);
                state(50_000, P);                        // the third drop, and from now on nothing gets through
                at(80_000);
                expect(countLog("unstable: 3 drops") >= 1, "a counts as unstable");
                expect(SharedConfig.currentProxy == a, "but nothing answers: no switch");
                at(95_000);                              // between two rounds: in one of them b's answer now would be a reason
                for (String h : new String[]{"a", "b"}) net(h, 500, 300);
                state(95_500, C);
                at(160_000);
                expect(SharedConfig.currentProxy == a, "the network is back, and a is still in use");
                break;
            }
            case "the-fastest-two-are-asked-again": { // REVIEW R193: eight answered 20 s ago; asking two of them is enough
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[24];
                for (int i = 0; i < 8; i++) {
                    all.add(proxy("c" + i));
                    kv[3 * i] = all.get(i + 1); kv[3 * i + 1] = 20_000L; kv[3 * i + 2] = 200L + i;
                    net("c" + i, 500, 200 + i);
                }
                seed(all, metas(kv));
                net("a", 10_000, -1);
                start(a, false);
                state(0, P);
                at(19_900);
                expect(ConnectionsManager.checks.size() == 3 && countChecks(all.get(1)) == 1 && countChecks(all.get(2)) == 1,
                        "a, and the two fastest (" + ConnectionsManager.checks + ")");
                at(20_100);
                expect(SharedConfig.currentProxy == all.get(1), "switched at 20 s to the fastest, c0");
                // Now that one is cut too, and so is c1. It never connects: the next round is at 30 s.
                net("c0", 10_000, -1);
                net("c1", 10_000, -1);
                at(39_900);
                expect(countChecks(all.get(2)) == 2 && countChecks(all.get(3)) == 1 && ConnectionsManager.checks.size() == 6, "c0, and then c1 and c2, the fastest that are left");
                at(40_100);
                expect(SharedConfig.currentProxy == all.get(3), "and c2, which answers, is chosen at 40 s");
                break;
            }
            case "the-others-when-the-fastest-are-silent": { // REVIEW R193: the two fastest are cut too; the others are asked soon
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[24];
                for (int i = 0; i < 8; i++) {
                    all.add(proxy("c" + i));
                    kv[3 * i] = all.get(i + 1); kv[3 * i + 1] = 20_000L; kv[3 * i + 2] = 200L + i;
                    net("c" + i, i < 2 ? 10_000 : 500, i < 2 ? -1 : 200 + i);
                }
                seed(all, metas(kv));
                net("a", 10_000, -1);
                start(a, false);
                state(0, P);
                at(14_900);
                expect(ConnectionsManager.checks.size() == 3, "a, c0 and c1 are asked, and are silent");
                at(15_100);
                expect(ConnectionsManager.checks.size() == 9, "2 s later the six others are asked too (" + ConnectionsManager.checks.size() + ")");
                at(19_900);
                expect(SharedConfig.currentProxy == a, "a is still waited for");
                at(20_100);
                expect(SharedConfig.currentProxy == all.get(3) && countChecks(a) == 1, "a failed, and the others had answered long before: c2 at 20 s, no later than without all this");
                break;
            }
            case "the-others-when-the-fastest-are-refused": { // the same without the engine: a refused proxy fails at once
                SharedConfig.ProxyInfo a = proxy("a"), c0 = proxy("c0"), c1 = proxy("c1"), c2 = proxy("c2");
                seed(Arrays.asList(a, c0, c1, c2), metas(c0, 20_000, 200, c1, 20_000, 201, c2, 20_000, 202));
                net("a", 5_000, -1);
                net("c0", 100, -1);
                net("c1", 150, -1);
                net("c2", 500, 202);
                start(a, false);
                state(0, P);
                at(10_300);
                expect(countChecks(c2) == 1, "c0 and c1 are refused at once: c2 is asked at 10.2 s");
                at(15_100);
                expect(SharedConfig.currentProxy == c2 && countChecks(a) == 1, "a failed at 15 s: switched to c2");
                break;
            }
            case "refused-like-the-fastest-two": { // and here a is refused first, before them
                SharedConfig.ProxyInfo a = proxy("a"), c0 = proxy("c0"), c1 = proxy("c1"), c2 = proxy("c2");
                seed(Arrays.asList(a, c0, c1, c2), metas(c0, 20_000, 200, c1, 20_000, 201, c2, 20_000, 202));
                net("a", 50, -1);
                net("c0", 100, -1);
                net("c1", 150, -1);
                net("c2", 500, 202);
                start(a, false);
                state(0, P);
                at(10_800);
                expect(SharedConfig.currentProxy == c2, "three refusals in 150 ms, and c2, asked then, is chosen at 10.7 s (" + SharedConfig.currentProxy + ")");
                expect(countChecks(a) == 1, "a refusal is a's own, whatever the others say: it is not asked again");
                break;
            }
            case "asked-again-only-once": { // REVIEW R193: the only sign of a network comes after a has failed
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), c0 = proxy("c0"), c1 = proxy("c1"), c2 = proxy("c2");
                seed(Arrays.asList(a, c0, c1, c2), metas(c0, 20_000, 200, c1, 20_000, 201, c2, 20_000, 202));
                for (String h : new String[]{"a", "c0", "c1"}) net(h, 10_000, -1);
                net("c2", 6_000, 900);                   // asked at 15 s, it answers at 21 s
                start(a, false);
                state(0, P);
                at(25_900);
                expect(countChecks(a) == 2 && SharedConfig.currentProxy == a, "a failed at 20 s with no sign of a network; c2 answers at 21 s: a is asked once more");
                at(26_100);
                expect(SharedConfig.currentProxy == c2, "it says nothing for 5 s, while c2 answered in 0.9: switched to c2 at 26 s (R209)");
                at(35_000);
                expect(countChecks(a) == 2 && countLog("again: the network may have been down") == 1, "asked again once, not over and over");
                break;
            }
            case "a-candidate-waiting-for-its-second-try": { // REVIEW R193: auto-switch asks it now, and does not wait for it
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), c0 = proxy("c0"), c1 = proxy("c1"), c2 = proxy("c2");
                seed(Arrays.asList(a, c0, c1, c2), metas(c0, 20_000, 200, c1, 20_000, 201, c2, 20_000, 202));
                for (String h : new String[]{"a", "c0", "c1", "c2"}) net(h, 10_000, -1);
                start(a, false);
                state(0, P);
                at(500);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Arrays.asList(c2)), rows); // Test All
                at(12_000);
                expect(ProxyCheckScheduler.getInstance().isPending(c2) && countChecks(c2) == 1, "c2 failed at 10.5 s; its second try waits for a sign of the network");
                net("c2", 500, 202);
                at(13_100);
                expect(countChecks(c2) == 2, "the round asks it at 13 s, with the two fastest");
                at(20_100);
                expect(SharedConfig.currentProxy == c2, "a failed: switched to c2 at 20 s");
                break;
            }
            case "an-outage-is-not-the-proxys-fault": { // REVIEW R193: the current proxy's check fell into an outage that has just ended
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 320));
                start(a, false);
                net("a", 10_000, -1);                    // asked at 10 s: the network is down until 18 s, and its last try came too early
                net("b", 5_600, 300);                    // asked at 13 s: they answer once the network is back
                net("c", 5_700, 320);
                state(0, P);
                at(18_500);
                net("a", 700, 280);
                state(18_600, C);                        // Telegram is back through a
                at(20_500);
                expect(SharedConfig.currentProxy == a, "a's check failed at 20 s, but the network had worked for 1.4 s only: a is asked again");
                at(60_000);
                expect(SharedConfig.currentProxy == a, "a answers, and is kept");
                expect(countChecks(a) == 2, "one more check was enough (" + countChecks(a) + ")");
                break;
            }
            case "a-slow-proxy-after-an-outage": { // REVIEW R209: the second look is short, but not for a proxy that always takes long
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 300_000, 1_800, b, 300_000, 300, c, 300_000, 320));
                start(a, false);
                net("a", 10_000, -1);                    // asked at 10 s: the network is down until 18 s
                net("b", 5_600, 300);
                net("c", 5_700, 320);
                state(0, P);
                at(18_500);
                net("a", 7_000, 1_900);
                at(27_500);
                expect(SharedConfig.currentProxy == a, "asked again at 20 s, it answers at 27 s, within four times the 1.8 s it took when it last worked: kept");
                state(27_600, C);
                net("a", 10_000, -1);                    // much later the network is down again, and then its second check never ends
                state(500_000, P);
                at(519_000);
                net("a", -1, 0);
                at(527_500);
                expect(SharedConfig.currentProxy == a && countChecks(a) == 4, "asked again at 520 s: it has 7.6 s this time (" + countChecks(a) + ")");
                at(527_700);
                expect(SharedConfig.currentProxy == b, "it says nothing: left after them");
                break;
            }
            case "a-slow-network-after-an-outage": { // REVIEW R209: the network has become a slow one: everybody takes long now
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 300_000, 250, b, 300_000, 300, c, 300_000, 320));
                start(a, false);
                net("a", 10_000, -1);
                net("b", 6_000, 2_400);                  // asked at 13 s, they answer at 19 s, slowly
                net("c", 6_500, 1_800);
                state(0, P);
                at(19_800);
                net("a", 7_000, 2_600);
                at(27_500);
                expect(SharedConfig.currentProxy == a && countChecks(a) == 2, "asked again at 20 s, it answers at 27 s, within four times what the best of the others took: kept");
                break;
            }
            case "one-failure-on-a-very-slow-link": { // REVIEW R211: emulator run 51453194364, GPRS: the best of the others took 5.7 s
                for (final boolean slow : new boolean[] {true, false}) {
                    final String n = slow ? "s" : "q";
                    AppGlobalConfig.engine = true;
                    final SharedConfig.ProxyInfo a = proxy(n + "a"), b = proxy(n + "b"), c = proxy(n + "c");
                    if (slow) seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 320));
                    else for (SharedConfig.ProxyInfo i : Arrays.asList(a, b, c)) memberOf("L1", i, 0);
                    final long t0 = AndroidUtilities.now;
                    if (slow) start(a, false); else userSelects(t0, a);
                    net(n + "a", 10_000, -1);
                    net(n + "b", slow ? 3_600 : 1_900, slow ? 3_600 : 1_900);
                    net(n + "c", slow ? 2_600 : 1_700, slow ? 2_600 : 1_700);
                    state(t0, P);
                    at(t0 + 15_000);
                    net(n + "a", 9_000, 9_000);
                    at(t0 + 20_100);
                    if (slow) {
                        expect(SharedConfig.currentProxy == a && countChecks(a) == 2, "its check failed at 20 s, but the others take seconds, too: it is asked again");
                        at(t0 + 32_000);
                        expect(SharedConfig.currentProxy == a, "it answers after 9 s, and is kept");
                        state(t0 + 33_000, C);
                        at(t0 + 200_000);
                    } else {
                        expect(SharedConfig.currentProxy == c && countChecks(a) == 1, "where the best takes 1.7 s, ten seconds are enough: left at once");
                    }
                }
                break;
            }
            case "a-silent-proxy-after-an-outage": { // REVIEW R209: "connected" only means that the transport is up (R112), so it buys no time
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 300_000, 300, c, 300_000, 320));
                start(a, false);
                net("a", 10_000, -1);
                net("b", 5_600, 300);
                net("c", 5_700, 320);
                state(0, P);
                state(20_100, C);
                at(24_900);
                expect(SharedConfig.currentProxy == a && countChecks(a) == 2, "asked again at 20 s, and Telegram seems connected");
                at(25_100);
                expect(SharedConfig.currentProxy == b, "it is silent for 5 s while the others answer in 0.3: left at 25 s");
                break;
            }
            case "a-cut-proxy-is-left-as-quickly-as-ever": { // REVIEW R193, the other side: the network works, the proxy is filtered
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(a, 20_000, 280, b, 20_000, 300, c, 20_000, 320));
                net("a", 10_000, -1);                    // connects, then silence (DPI): the state says "connected" now and then
                net("b", 800, 300);
                net("c", 900, 320);
                start(a, false);
                state(0, P);
                state(6_000, C);
                state(14_000, P);
                state(18_000, C);
                at(20_050);
                expect(SharedConfig.currentProxy == b, "left at 20 s, the moment its check has failed");
                expect(countChecks(a) == 1, "after one check of a (" + countChecks(a) + ")");
                break;
            }
            case "a-dead-proxy-just-chosen-and-ten-seconds": // R252: on a quick link others have 5 s; the round, 10 s after the drop, would find that check over and ask again
            case "a-dead-proxy-the-user-has-just-chosen": { // REVIEW R207: its new row on screen has it checked at once; auto-switch finds that check running
                AppGlobalConfig.engine = true;
                final boolean ten = name.endsWith("ten-seconds");
                final List<SharedConfig.ProxyInfo> all = working(9, ten ? 20 * 60_000L : 60_000); // asked again: their answers show that the link is quick
                SharedConfig.proxyRotationEnabled = true;
                SharedConfig.proxyRotationTimeout = ten ? 1 : 0; // 10 s, or 5
                state(1_000, C);
                screen(all, 0);
                at(40_000);
                final SharedConfig.ProxyInfo dead = proxy("dead"); // from a link
                net("dead", 10_000, -1);
                memberOf(ListMerger.MY_PROXIES, dead, 0);
                userSelects(40_000, dead);
                setState(P);
                rowsNow(new ArrayList<>(Collections.singletonList(dead)));
                final long ms = untilSwitched(dead, 60_000);
                // With ten seconds nobody else is asked while its check runs: the network may have been down, and it has a short second look (R193, R209).
                expect(ms > 0 && ms <= (ten ? 16_000 : 11_000), "left as soon as its check has failed (after " + ms / 1000.0 + " s)");
                expect(countChecks(dead) == (ten ? 2 : 1), "after " + (ten ? "that check and a short one (" : "that one check (") + countChecks(dead) + ")");
                break;
            }
            case "a-drop-the-proxy-survives": { // REVIEW R190: the current proxy answers, so nobody else is asked
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[24];
                for (int i = 0; i < 8; i++) {
                    all.add(proxy("c" + i));
                    kv[3 * i] = all.get(i + 1); kv[3 * i + 1] = 300_000L; kv[3 * i + 2] = 200L + i;
                    net("c" + i, 500, 200 + i);
                }
                seed(all, metas(kv));
                net("a", 1_200, 700);
                start(a, false);
                state(0, P);
                at(30_000);
                int others = 0;
                for (int i = 1; i <= 8; i++) others += countChecks(all.get(i));
                expect(countChecks(a) >= 1 && SharedConfig.currentProxy == a, "the current proxy is checked, answers, and is kept");
                expect(others == 0, "none of the 8 candidates was contacted (" + others + ")");
                break;
            }
            case "a-slow-link-keeps-a-working-proxy": { // REVIEW R190: the candidates' checks must not starve the current one's
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a");
                all.add(a);
                Object[] kv = new Object[24];
                for (int i = 0; i < 8; i++) {
                    all.add(proxy("c" + i));
                    kv[3 * i] = all.get(i + 1); kv[3 * i + 1] = 300_000L; kv[3 * i + 2] = 200L + i;
                }
                seed(all, metas(kv));
                SharedLink link = new SharedLink(900, 1_500);          // GPRS: a plain proxy's check needs 0.9 s of the link
                link.work.put(a.settings.getAddress(), 2_400.0);       // the current one is fake-TLS: 2.4 s
                ConnectionsManager.link = link;
                start(a, false);
                state(0, P);
                at(60_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.sets == 0,
                        "a proxy that works on a slow link is not left (" + SharedConfig.currentProxy + ", " + ConnectionsManager.sets + " switches)");
                break;
            }
            case "test-all-on-a-slow-link": { // REVIEW R189: 40 good proxies that eight at once cannot check in 10 s
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 40; i++) all.add(proxy("g" + i));
                seed(all, metas());
                SharedLink link = new SharedLink(1_400, 2_000);
                ConnectionsManager.link = link;
                start(all.get(0), false);
                state(1_000, C);
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(all, rows);
                at(400_000);
                int bad = 0;
                for (SharedConfig.ProxyInfo i : all) if (ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(i), false))) bad++;
                expect(sch.isIdle(), "every proxy has its verdict");
                expect(bad == 0, "no working proxy is called Unavailable (" + bad + " of 40)");
                expect(link.most == 8, "it started at full speed (" + link.most + ")");
                // Another network: what was learned about the slow one is forgotten.
                SharedLink wifi = new SharedLink(20, 300);
                ConnectionsManager.link = wifi;
                ApplicationLoader.networkType = 0;
                sch.recheck(all, rows);
                at(400_100);
                expect(wifi.most == 8, "on another network it is at full speed again at once (" + wifi.most + ")");
                break;
            }
            case "fake-tls-on-a-slow-link": { // REVIEW R189: plain answers must not set a pace that fake-TLS checks cannot keep
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedLink link = new SharedLink(900, 1_500);              // GPRS: a plain check needs 0.9 s of the link
                for (int i = 0; i < 60; i++) {
                    if (i % 7 < 3) {                                        // 3 of 7 are fake-TLS, as in the test list
                        all.add(new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, "t" + i, 443, "ee" + SECRET.substring(2) + "676f6f676c652e636f6d", true)));
                        link.work.put("t" + i, 2_600.0);
                    } else {
                        all.add(proxy("g" + i));
                    }
                }
                seed(all, metas());
                ConnectionsManager.link = link;
                start(all.get(3), false);
                state(1_000, C);
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(all, rows);
                long done = -1;
                for (long t = 5_000; t <= 600_000 && done < 0; t += 1_000) {
                    at(t);
                    if (sch.isIdle()) done = t;
                }
                int bad = 0;
                for (SharedConfig.ProxyInfo i : all) if (ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(i), false))) bad++;
                expect(bad == 0, "no working proxy, fake-TLS or plain, is called Unavailable (" + bad + " of 60)");
                expect(done > 0 && done <= 140_000, "and all have their verdict in time: 153 s if they counted as plain ones (" + done / 1000 + " s)");
                break;
            }
            case "blocked-proxies-do-not-slow-the-rest": { // REVIEW R189: silence is not always our own load
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedLink link = new SharedLink(20, 300);
                for (int i = 0; i < 64; i++) {
                    all.add(proxy("b" + i));
                    if (i % 16 != 15) link.dead.add("b" + i);          // 60 of 64 are blocked, the first 15 among them
                }
                seed(all, metas());
                ConnectionsManager.link = link;
                start(all.get(15), false);
                state(1_000, C);
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.linkIsQuick();                                      // the list had just been downloaded at once
                sch.recheck(all, rows);
                at(21_700);
                expect(!ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(all.get(15)), false)) && ProxyListsStore.meta(id(all.get(15)), false).lastOkAt > 0,
                        "the first working proxy, 16th in the list, is found in the second round, as before");
                at(175_000);
                expect(sch.isIdle(), "60 blocked ones, two tries each, eight at a time: done within 175 s, as before");
                break;
            }
            case "a-list-that-came-quickly-proves-the-link": { // REVIEW R189: silence in it is its proxies' own
                AppGlobalConfig.engine = true;
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                SharedLink link = new SharedLink(20, 300);
                ConnectionsManager.link = link;
                start(x, false);
                state(1_000, C);
                final StringBuilder list = new StringBuilder("#profile-title: Blocked\n");
                for (int i = 0; i < 100; i++) {
                    list.append("tg://proxy?server=blocked-").append(i).append(".example.com&port=443&secret=dd0000000000000000000000000000")
                            .append(String.format("%04x", i)).append('\n');
                    link.dead.add("blocked-" + i + ".example.com");
                }
                String url = "https://example.com/blocked.txt";
                SimHttp.serve(url, list.toString());
                final ProxyListsController.Preview[] got = {null};
                ProxyListsController.getInstance().preview(org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(url, null), (p, ex, pr) -> got[0] = p);
                at(2_000);
                final ListsState.ListInfo[] added = {null};
                ProxyListsController.getInstance().addPreviewed(got[0], (l, existed, problem, n) -> added[0] = l);
                final int before = ConnectionsManager.checks.size();
                ProxyCheckScheduler.getInstance().recheck(ProxyListsController.members(added[0].id), rows);
                at(33_000);
                final int asked = ConnectionsManager.checks.size() - before;
                expect(list.length() >= 8 * 1024 && asked >= 75, "round after round, though none answers, and those that are silent hold up nobody (R252: " + asked + " checked in 31 s; 32 when each kept its place for 10 s)");
                break;
            }
            case "dead-proxies-on-a-slow-link": { // REVIEW R189: at the lower pace a dead proxy does not hold its place for 10 s
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedLink link = new SharedLink(1_400, 1_500);
                for (int i = 0; i < 48; i++) {
                    all.add(proxy("m" + i));
                    if (i >= 12 && i % 2 == 0) link.dead.add("m" + i); // good ones first, then every other one is dead
                }
                seed(all, metas());
                ConnectionsManager.link = link;
                start(all.get(0), false);
                state(1_000, C);
                ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(all, rows);
                long done = -1;
                for (long t = 5_000; t <= 600_000 && done < 0; t += 1_000) {
                    at(t);
                    if (sch.isIdle()) done = t;
                }
                at(done + 11_000);                          // the last ones to fail are stored when Telegram has stayed connected for a while (R244)
                int wrong = 0;
                for (SharedConfig.ProxyInfo i : all) {
                    if (ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(i), false)) != link.dead.contains(i.settings.getAddress())) wrong++;
                }
                expect(wrong == 0, "every verdict is right: 30 good, 18 dead (" + wrong + " wrong)");
                expect(done > 0 && done <= 155_000, "and in good time: one at a time would take 450 s, and 179 s if a silent one kept its place (" + done / 1000 + " s)");
                break;
            }
            case "a-known-list-on-a-slow-link": { // REVIEW R210: four of ten were dead last time, so they come last (R205), and their silence is no news
                AppGlobalConfig.engine = true;
                final SharedLink link = new SharedLink(900, 1_500);       // GPRS, from the start
                final List<SharedConfig.ProxyInfo> all = mixedList(100, 4, link);
                ConnectionsManager.link = link;
                start(all.get(4), false);
                state(1_000, C);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                final int[] r = verdicts(all, link, 1_200_000);
                expect(r[0] == 0, "no working proxy is called Unavailable (" + r[0] + " of 60)");
                expect(r[1] > 0 && r[1] <= 500, "and all have their verdict (" + r[1] + " s)");
                break;
            }
            case "a-few-that-die-slow-nothing-down": { // REVIEW R210, the other side: five have been blocked, on a link that is as quick as before
                final List<SharedConfig.ProxyInfo> all = working(46, 20 * 60_000L);
                blocked(1, 45);                                           // 1 to 5 worked the last time, the others did not
                for (int i = 6; i < 46; i++) ProxyListsStore.meta(id(all.get(i)), true).failStreak = 1;
                state(0, C);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.checkNow(all.get(0), null);                           // quick
                at(1_000);
                sch.recheck(new ArrayList<>(all.subList(1, 46)), new ArrayList<>());
                while (!sch.isIdle() && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 500);
                final double s = (AndroidUtilities.now - 1_000) / 1000.0;
                expect(s <= 72, "five silent ones, twice each, and forty dead ones: eight at a time all the way (" + s + " s)");
                expect(countLog("is the link still quick?") == 1, "that is asked once: a second silence is no news, nor is a dead one's (" + countLog("is the link still quick?") + ")");
                break;
            }
            case "test-all-meets-auto-switch": { // REVIEW R212: the network is gone for half a minute; auto-switch asks its candidates, the user all of them
                final String[] who = {"auto-switch asks first: ", "the user asks first: ", "the user's have failed once already: "};
                for (int k = 0; k < 3; k++) {
                    if (k == 0) {
                        final List<SharedConfig.ProxyInfo> all = working(20, 20 * 60_000L);
                        SharedConfig.proxyRotationEnabled = true;
                        state(0, C);
                        screen(all, 0);
                    }
                    final List<SharedConfig.ProxyInfo> all = new ArrayList<>(SharedConfig.proxyList);
                    final long t0 = k > 0 ? AndroidUtilities.now + 60_000 : 60_000;
                    ageWallClock(10 * 60_000L);
                    at(t0);
                    for (int i = 0; i < 20; i++) net("p" + i, 10_000, -1);
                    state(t0, P);
                    at(t0 + new int[] {13_500, 12_500, 1_000}[k]);        // the round begins at 10 s, its candidates are asked at 13 s
                    ProxyCheckScheduler.getInstance().recheck(all, new ArrayList<>());
                    at(t0 + 22_000);
                    for (int i = 0; i < 20; i++) net("p" + i, 500, 200 + i);
                    state(t0 + 26_000, C);
                    at(t0 + 60_000);
                    int dead = 0;
                    for (SharedConfig.ProxyInfo p : all) if (!p.available || p.checking) dead++;
                    expect(dead == 0, who[k] + "half a minute after the network came back all twenty are Available (" + dead + " are not)");
                    expect(all.stream().noneMatch(p -> meta(p).failStreak > 0), "and no failure is stored");
                }
                // Once more, but the user leaves the screen: nobody waits for those second tries any more.
                final long t0 = AndroidUtilities.now + 60_000;
                ageWallClock(10 * 60_000L);
                at(t0);
                for (int i = 0; i < 20; i++) net("p" + i, 10_000, -1);
                state(t0, P);
                at(t0 + 13_500);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(SharedConfig.proxyList), new ArrayList<>());
                at(t0 + 15_000);
                closeScreen();
                final int from = FileLog.lines.size();
                at(t0 + 24_000);
                for (int i = 0; i < 20; i++) net("p" + i, 500, 200 + i);
                state(t0 + 26_000, C);
                at(t0 + 90_000);
                int shared = 0, again = 0;
                for (SharedConfig.ProxyInfo p : SharedConfig.proxyList) {
                    final String check = "check " + ProxyCheckScheduler.tag(id(p)) + " ";
                    if (FileLog.lines.stream().skip(from).noneMatch(l -> l.contains(check + "failed (auto-switch"))) continue;
                    shared++;
                    if (FileLog.lines.stream().skip(from).anyMatch(l -> l.contains(check + "started") && l.contains("second try"))) again++;
                }
                expect(shared >= 3 && again == 0, "after the screen is closed there are none (" + again + " of " + shared + ")");
                break;
            }
            case "the-best-ones-on-screen-in-an-outage": { // REVIEW R212: auto-switch's candidates are the rows on screen; sixty others have been blocked
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                for (int i = 0; i < 100; i++) net("p" + i, 10_000, -1);
                state(60_000, P);
                at(72_500);
                screen(all, 0);
                rows = new ArrayList<>(all.subList(1, 9));
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                at(82_000);
                for (int i = 0; i < 40; i++) net("p" + i, 500, 200 + i);
                net("p0", 10_000, -1);                                    // the one in use has been blocked as well
                final long t0 = AndroidUtilities.now;
                while (rows.stream().anyMatch(p -> !p.available || p.checking) && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 250);
                expect(AndroidUtilities.now - t0 <= 10_000, "the rows on screen have their second tries before the hundred (" + (AndroidUtilities.now - t0) / 1000.0 + " s after the network came back)");
                at(AndroidUtilities.now + 240_000);
                expect(all.stream().allMatch(p -> p.availableCheckTime >= t0 && !p.checking), "and all hundred have been asked in the end, as the user wished ("
                        + all.stream().filter(p -> p.availableCheckTime < t0).count() + " have not)");
                break;
            }
            case "auto-switch-waits-for-no-second-try": { // REVIEW R212: its first eight are dead, and the user has just asked for all twenty
                final List<SharedConfig.ProxyInfo> all = working(20, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                blocked(0, 8);
                state(60_000, P);
                at(72_500);
                ProxyCheckScheduler.getInstance().recheck(all, new ArrayList<>());
                final long ms = untilSwitched(all.get(0), 120_000) + 12_500;
                expect(ms <= 29_000, "it goes on to the next ones as soon as they have failed (switched after " + ms / 1000.0 + " s)");
                break;
            }
            case "once-auto-switch-has-decided": { // REVIEW R213: the best eight are dead, then it asks for all the others, and most of these are dead, too
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                ageWallClock(20 * 60_000L);
                final long[] told = {0};
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> told[0] = AndroidUtilities.now, NotificationCenter.proxyChecksStarted);
                state(0, C);
                for (int i = 0; i < 100; i++) net("p" + i, i % 10 == 9 ? 500 : 10_000, i % 10 == 9 ? 200 + i : -1);
                state(1_000, P);
                final long ms = untilSwitched(all.get(0), 120_000);
                int asked = ConnectionsManager.checks.size();
                state(AndroidUtilities.now, C);
                at(AndroidUtilities.now + 100);
                int checking = 0;
                for (SharedConfig.ProxyInfo p : all) if (p.checking) checking++;
                expect(checking <= 12 && told[0] >= 23_500, "the rows of those that were not asked say Checking no longer, and the screens hear of it (" + checking + " do)");
                at(AndroidUtilities.now + 120_000);
                expect(ms > 0 && ConnectionsManager.checks.size() - asked <= 4, "it has another one after " + ms / 1000.0 + " s, and then nobody else is checked (" + (ConnectionsManager.checks.size() - asked) + " checks more)");
                // The user is quicker: nobody has answered yet when another one is chosen.
                ageWallClock(20 * 60_000L);
                for (int i = 0; i < 100; i++) net("p" + i, 10_000, -1);
                final long t0 = AndroidUtilities.now;
                state(t0, P);
                at(t0 + 26_000);
                net("p50", 500, 250);
                userSelects(t0 + 26_000, all.get(50));
                state(t0 + 27_000, C);
                asked = ConnectionsManager.checks.size();
                at(t0 + 150_000);
                expect(ConnectionsManager.checks.size() - asked <= 4, "nor once the user has chosen (" + (ConnectionsManager.checks.size() - asked) + " checks more)");
                break;
            }
            case "one-answers-before-the-verdict": { // REVIEW R213: without the engine four go at once, and the proxy in use still has its time when the first of the others answers: nobody else is asked for that
                final List<SharedConfig.ProxyInfo> all = working(30, 20 * 60_000L, false);
                SharedConfig.proxyRotationEnabled = true;
                ageWallClock(20 * 60_000L);
                state(0, C);
                for (int i = 0; i < 30; i++) net("p" + i, i == 1 ? 500 : 5_000, i == 1 ? 200 : -1);
                state(1_000, P);
                final long ms = untilSwitched(all.get(0), 60_000);
                expect(ms > 0 && ConnectionsManager.checks.size() <= 4, "it has another one after " + ms / 1000.0 + " s, and " + ConnectionsManager.checks.size() + " checks were enough: " + ConnectionsManager.checks);
                break;
            }
            case "a-web-proxy-in-use-waits-its-turn": { // REVIEW R213: another WEB proxy is being checked, and they go one at a time
                final SharedConfig.ProxyInfo web = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w0", 443, SECRET, true));
                final SharedConfig.ProxyInfo other = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w1", 443, SECRET, true));
                final List<SharedConfig.ProxyInfo> all = working(9, 20 * 60_000L);
                SharedConfig.proxyList.add(web);
                SharedConfig.proxyList.add(other);
                SharedConfig.currentProxy = web;
                SharedConfig.proxyRotationEnabled = true;
                net("w0", 10_000, -1);
                net("w1", 25_000, -1);
                state(0, C);
                at(59_000);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Collections.singletonList(other)), new ArrayList<>());
                state(60_000, P);
                final long ms = untilSwitched(web, 120_000);
                expect(ms > 0 && ms <= 22_500, "its check has not even begun when the others have answered; after 12 s it is left (after " + ms / 1000.0 + " s, " + all.size() + " others)");
                break;
            }
            case "dead-ones-that-meet-auto-switch": { // REVIEW R212: ten that were dead already get one try, as in any Test All
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                final Object[] kv = new Object[60];
                for (int i = 0; i < 20; i++) {
                    all.add(proxy("p" + i));
                    kv[3 * i] = all.get(i); kv[3 * i + 1] = 20 * 60_000L; kv[3 * i + 2] = i < 10 ? 200L + i : -1L;
                    net("p" + i, 500, 200L + i);
                }
                AppGlobalConfig.engine = true;
                seed(all, metas(kv));
                start(all.get(0), false);
                state(0, C);
                at(60_000);
                blocked(0, 19);
                net("p9", 500, 209);
                state(60_000, P);
                at(84_000);                                               // the best eight are dead; the round has just asked the rest
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(all.subList(10, 20)), new ArrayList<>());
                at(180_000);
                long most = 0;
                for (int i = 10; i < 20; i++) most = Math.max(most, countChecks(all.get(i)));
                expect(most == 1 && all.stream().skip(10).noneMatch(p -> p.available || p.checking), "each was asked once, and says Unavailable (" + most + ")");
                break;
            }
            case "check-now-meets-auto-switch": { // REVIEW R212: Check Now on one that auto-switch is asking in an outage, during a Test All
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                for (int i = 0; i < 100; i++) net("p" + i, 10_000, -1);
                state(60_000, P);
                at(72_000);
                ProxyCheckScheduler.getInstance().recheck(all, new ArrayList<>());
                at(73_500);
                ProxyCheckScheduler.getInstance().checkNow(all.get(5), null);
                at(82_000);
                for (int i = 0; i < 40; i++) net("p" + i, 500, 200 + i);
                at(89_500);
                expect(all.get(5).available && !all.get(5).checking, "its second try comes before the hundred: Available 7.5 s after the network came back");
                break;
            }
            case "an-outage-on-the-open-screen": { // REVIEW R215: the screen has good results; auto-switch asks for all of them in the outage
                final List<SharedConfig.ProxyInfo> all = working(30, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                screen(all, 8);
                at(60_000);
                for (int i = 0; i < 30; i++) net("p" + i, 10_000, -1);
                state(60_000, P);
                at(149_000);
                final long gone = all.stream().filter(p -> !p.available).count();
                for (int i = 0; i < 30; i++) net("p" + i, 500, 200 + i);
                state(150_000, C);
                at(165_000);
                expect(gone == 30, "nobody answers: all say Unavailable (" + gone + ")");
                expect(all.stream().allMatch(p -> p.available && !p.checking), "a quarter of a minute after the outage all say Available again (" + all.stream().filter(p -> !p.available).count() + " do not)");
                // Once more, and auto-switch's checks end while the user is in another app, for less than the sweep's 30 s.
                at(200_000);
                ageWallClock(10 * 60_000L);
                for (int i = 0; i < 30; i++) net("p" + i, 10_000, -1);
                leave();
                at(201_000);
                resume();                                                 // the last sweep
                state(202_000, P);                                        // the round begins at 212 s, its candidates are asked at 215 s
                at(224_000);
                leave();
                at(229_000);
                resume();
                for (int i = 0; i < 30; i++) net("p" + i, 500, 200 + i);
                state(230_000, C);
                at(250_000);
                expect(countLog("(auto-switch, not stored)") > 30 && all.stream().allMatch(p -> p.available && !p.checking), "and again after a look at another app (" + all.stream().filter(p -> !p.available).count() + " do not)");
                closeScreen();
                // The same without the screen: nobody sees them, and nobody asks for more than auto-switch needs.
                at(300_000);
                ageWallClock(10 * 60_000L);
                for (int i = 0; i < 30; i++) net("p" + i, 10_000, -1);
                state(300_000, P);
                at(389_000);
                for (int i = 0; i < 30; i++) net("p" + i, 500, 200 + i);
                state(390_000, C);
                at(400_000);                                              // the round's own checks have ended
                final int asked = ConnectionsManager.checks.size();
                at(500_000);
                expect(ConnectionsManager.checks.size() == asked, "with the screen closed nobody asks (" + (ConnectionsManager.checks.size() - asked) + " checks)");
                break;
            }
            case "from-one-tunnel-into-the-next": { // REVIEW R216: a few seconds of network between two outages; Auto-switch is off
                final List<SharedConfig.ProxyInfo> all = working(12, 20 * 60_000L);
                for (int i = 0; i < 11; i++) net("p" + i, 3_000, 2_900);
                blocked(11, 11);                                          // p11 has died
                meta(all.get(10)).lastOkAt = 0;                           // p10 was dead at its last check, and works again
                meta(all.get(10)).failStreak = 1;
                all.get(10).available = false;
                tunnels(60_000, 90_000, 93_000, 125_000);
                state(0, C);
                state(63_000, P);
                screen(all, 8);
                at(65_000);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                state(90_400, C);                                         // the station: their second tries go
                state(96_000, P);
                at(124_000);
                expect(countLog("failed again") >= 6, "these have failed as well (" + countLog("failed again") + ")");
                expect(all.stream().noneMatch(p -> p != all.get(10) && meta(p).failStreak > 0) && meta(all.get(10)).failStreak == 1, "nothing of that is a verdict");
                state(125_500, C);
                at(170_000);
                expect(all.subList(0, 11).stream().allMatch(p -> p.available && meta(p).failStreak == 0), "after the second tunnel the eleven that work say so");
                expect(!all.get(11).available && meta(all.get(11)).failStreak == 1, "and the dead one is known to be dead");
                expect(kept("oneMoreTry") == 0 && kept("retries") == 0, "nothing is left to do");
                // Once more, and the user leaves the screen while they have their one more try.
                ageWallClock(20 * 60_000L);
                tunnels(200_000, 230_000, 233_000, 265_000);
                state(203_000, P);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                state(230_400, C);
                state(236_000, P);
                state(265_500, C);
                at(266_000);
                final int trying = kept("oneMoreTry");
                closeScreen();
                expect(trying > 0 && kept("oneMoreTry") == 0 && kept("retries") == 0, "nor when the screen closes (" + trying + " had one more try)");
                break;
            }
            case "dead-ones-without-a-connection": { // REVIEW R216: the proxy in use has died, Auto-switch is off: is it the network?
                final List<SharedConfig.ProxyInfo> all = working(12, 20 * 60_000L);
                blocked(0, 0);
                blocked(8, 11);
                for (int i = 8; i < 12; i++) {                            // these four were dead before
                    meta(all.get(i)).lastOkAt = 0;
                    meta(all.get(i)).failStreak = 1;
                    all.get(i).available = false;
                }
                state(0, C);
                state(60_000, P);
                final long[] told = {0};
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> { if (more[0] == all.get(8)) told[0] = AndroidUtilities.now; }, NotificationCenter.proxyCheckDone);
                ProxyCheckScheduler.getInstance().recheck(all, new ArrayList<>());
                at(65_700);                                               // they began at 60.5 s, when the first ones had answered, and had 5 s (R252)
                expect(all.subList(8, 12).stream().noneMatch(p -> p.available || p.checking), "the four say Unavailable at once");
                expect(countLog("an outage? asking") == 1 && meta(all.get(8)).failStreak == 1, "one that answered is asked whether the network works, once for all four");
                at(66_100);
                expect(all.subList(8, 12).stream().allMatch(p -> meta(p).failStreak == 2) && told[0] >= 65_900, "it does: they are dead, and who counts them hears of it (at " + told[0] / 1000.0 + " s)");
                at(80_000);
                sch().checkNow(all.get(1), null);                         // a sign for the one in use, which has its second try
                at(120_000);
                expect(all.subList(8, 12).stream().allMatch(p -> countChecks(p) == 1), "each was asked once");
                expect(countLog("an outage? asking") <= 2 && kept("retries") == 0, "and so it is for the proxy in use, after its second try (" + countLog("an outage? asking") + " questions)");
                // While others answer nobody has to ask.
                final long before = countLog("an outage? asking");
                net("p1", 4_000, 201);
                final List<SharedConfig.ProxyInfo> two = Arrays.asList(all.get(1), all.get(8));
                ProxyCheckScheduler.getInstance().recheck(two, new ArrayList<>());
                at(126_000);
                expect(meta(all.get(8)).failStreak == 3 && countLog("an outage? asking") == before, "an answer a second before the failure says as much (" + (countLog("an outage? asking") - before) + " questions)");
                // Nor while Telegram is connected all the time.
                state(140_000, C);
                ProxyCheckScheduler.getInstance().recheck(all.subList(8, 12), new ArrayList<>());
                at(161_000);
                expect(meta(all.get(8)).failStreak == 4 && countLog("an outage? asking") == before, "and so does a connection that holds (" + (countLog("an outage? asking") - before) + " questions)");
                break;
            }
            case "a-sign-that-is-always-late": { // REVIEW R216: connecting takes long here; a dead proxy is not asked for ever
                final List<SharedConfig.ProxyInfo> all = working(3, 20 * 60_000L);
                blocked(0, 0);
                blocked(2, 2);
                net("p1", 6_000, 900);
                meta(all.get(2)).lastOkAt = 0;
                meta(all.get(2)).failStreak = 1;
                state(0, C);
                state(60_000, P);
                screen(all, 3);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                at(400_000);
                expect(countChecks(all.get(2)) == 3 && meta(all.get(2)).failStreak == 2, "one more try, once more by itself (R227), and that is it (" + countChecks(all.get(2)) + " checks)");
                expect(kept("oneMoreTry") == 0 && kept("retries") == 0 && ProxyCheckScheduler.getInstance().isIdle(), "nothing is left to do");
                break;
            }
            case "a-web-proxy-in-the-way": { // REVIEW R218: the screen opens in an outage; a dead WEB proxy among fake-TLS ones, which need two places each
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    all.add(new SharedConfig.ProxyInfo(i == 39 ? new ProxySettings(ProxySettings.Type.WEB, "w", 443, SECRET, true)
                            : new ProxySettings(ProxySettings.Type.MTPROTO, "t" + i, 443, "ee" + SECRET.substring(2) + "676f6f676c652e636f6d", true)));
                    net(all.get(i).settings.getAddress(), i == 39 ? 30_000 : 10_000, -1);
                }
                SharedConfig.proxyList.addAll(all);
                seed(all, metas());
                start(all.get(0), false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                screen(all, 8);
                at(5_000);
                ProxyCheckScheduler.getInstance().checkNow(all.get(39), null); // it has its turn when the first eight have failed
                at(12_000);
                for (int i = 0; i < 39; i++) net("t" + i, 500, 300);
                state(12_500, C);
                final long done = doneAfter(all, 39, 200_000)[0];
                expect(done > 0 && done <= 25_000, "a WEB proxy's 30 s hold nobody up for longer than another check: all others have their results " + (done - 12_000) / 1000.0 + " s after the outage");
                break;
            }
            case "nobody-has-ever-answered": { // REVIEW R216: a dead proxy in use that takes the connection makes Telegram "connected" for seconds (R112)
                final List<SharedConfig.ProxyInfo> all = working(3, 20 * 60_000L);
                blocked(0, 2);
                meta(all.get(2)).lastOkAt = 0;
                meta(all.get(2)).failStreak = 1;
                state(0, P);
                screen(all, 3);
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                for (int i = 1; i <= 30; i++) {
                    state(14_000 * i, C);
                    state(14_000 * i + 2_500, P);
                }
                long most = 0;
                for (SharedConfig.ProxyInfo p : all) most = Math.max(most, countLog("check " + ProxyCheckScheduler.tag(id(p)) + " started"));
                expect(most <= 3 && all.stream().allMatch(p -> meta(p).failStreak > 0), "that is no reason to ask them for ever: three tries at most, and they are dead (" + most + ")");
                expect(kept("oneMoreTry") == 0 && ProxyCheckScheduler.getInstance().isIdle(), "nothing is left to do");
                break;
            }
            case "a-failure-without-a-network": { // REVIEW R216: it ends while the phone has none; that comes back a moment later, and others answer
                final List<SharedConfig.ProxyInfo> all = working(9, 5 * 60_000L);
                meta(all.get(8)).lastOkAt = 0;                            // dead at its last check, and works again
                meta(all.get(8)).failStreak = 1;
                all.get(8).available = false;
                tunnels(60_200, 72_200);
                state(0, C);
                at(60_000);
                screen(all, 8);
                ApplicationLoader.online = false;
                state(62_000, 2);
                ProxyCheckScheduler.getInstance().checkNow(all.get(8), null);
                at(71_990);
                expect(all.get(8).checking, "its only try runs");
                at(72_100);
                expect(!all.get(8).available && meta(all.get(8)).failStreak == 1 && countLog("an outage? asking") == 0, "it has failed: nobody has to ask why");
                ApplicationLoader.online = true;
                state(72_300, P);
                net("p1", 100, 90);
                ProxyCheckScheduler.getInstance().checkNow(all.get(1), null);
                at(73_000);
                expect(all.get(1).ping == 90 && meta(all.get(8)).failStreak == 1, "another one answers half a second later: that does not make it a verdict");
                state(73_300, C);
                at(90_000);
                expect(all.get(8).available && meta(all.get(8)).failStreak == 0, "it is asked again, and works");
                break;
            }
            case "a-check-that-cannot-begin": { // REVIEW R217: a WEB proxy in use, an outage of 22 s, and another WEB proxy whose check takes 30
                final SharedConfig.ProxyInfo web = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w0", 443, SECRET, true));
                final SharedConfig.ProxyInfo other = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w1", 443, SECRET, true));
                working(9, 20 * 60_000L);
                SharedConfig.proxyList.add(web);
                SharedConfig.proxyList.add(other);
                SharedConfig.currentProxy = web;
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                for (int i = 0; i < 9; i++) net("p" + i, 10_000, -1);
                net("w0", 10_000, -1);
                net("w1", 30_000, -1);
                state(60_000, P);
                at(71_000);                                               // its first check has begun; the other one's comes right after it
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Collections.singletonList(other)), new ArrayList<>());
                at(82_000);
                for (int i = 0; i < 9; i++) net("p" + i, 500, 200 + i);
                net("w0", 1_000, 900);
                state(84_000, C);
                at(100_000);
                expect(countLog("again: the network may have been down") == 1 && SharedConfig.currentProxy == web, "its second look had no turn: that is no silence. Telegram is connected through it again, and it is kept");
                break;
            }
            case "a-second-look-that-begins-late": { // REVIEW R217: a slow link with two checks at once, and a fake-TLS proxy in use, whose check needs both places
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo tls = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, "tls", 443, "ee" + SECRET.substring(2) + "676f6f676c652e636f6d", true));
                SharedConfig.proxyList.add(tls);
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>(Collections.singletonList(tls));
                final Object[] kv = new Object[27];
                for (int i = 0; i < 8; i++) all.add(proxy("p" + i));
                for (int i = 0; i < 9; i++) {
                    kv[3 * i] = all.get(i); kv[3 * i + 1] = 20 * 60_000L; kv[3 * i + 2] = 1_600L + i;
                    net(all.get(i).settings.getAddress(), 10_000, -1);
                }
                seed(all, metas(kv));
                start(tls, false);
                state(0, C);
                state(60_000, P);                                         // an outage; the round begins at 70 s, the others are asked at 73 s
                at(79_900);
                net("tls", 4_000, 3_900);
                for (int i = 0; i < 8; i++) net("p" + i, 2_000, 1_900);
                net("p1", 10_000, -1);                                    // one of them has been blocked since
                net("p2", 10_000, -1);
                at(82_900);
                ProxyCheckScheduler.getInstance().recheck(Arrays.asList(all.get(2), all.get(3)), new ArrayList<>());
                at(130_000);
                expect(countLog("auto-switch round (") >= 3 && SharedConfig.currentProxy == tls, "it answers 13 s after it was asked for, and 4 s after its check began: it is kept");
                break;
            }
            case "it-is-kept-while-others-wait": { // REVIEW R213: the candidates are WEB proxies, which are checked one at a time
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo a = proxy("a");
                final List<SharedConfig.ProxyInfo> others = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    others.add(new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w" + i, 443, SECRET, true)));
                    net("w" + i, 10_000, -1);
                }
                SharedConfig.proxyList.addAll(others);
                final List<SharedConfig.ProxyInfo> all = new ArrayList<>(others);
                all.add(0, a);
                seed(all, metas());
                net("a", 4_000, 3_900);
                start(a, false);
                final long[] told = {0};
                NotificationCenter.getGlobalInstance().addObserver((what, account, more) -> told[0] = AndroidUtilities.now, NotificationCenter.proxyChecksStarted);
                state(0, C);
                state(10_000, P);                                         // the round begins at 20 s, the others are asked at 23 s
                at(23_900);
                expect(others.stream().allMatch(p -> p.checking), "the five say Checking");
                at(24_500);
                expect(countLog("auto-switch round ended: the current proxy answered") == 1 && others.stream().filter(p -> p.checking).count() == 1, "it answers, and the four that have not been asked no longer say so");
                expect(told[0] >= 24_000, "their rows are drawn again (at " + told[0] / 1000.0 + " s)");
                break;
            }
            case "a-round-in-the-middle-of-a-comparison": { // REVIEW R213: "Prefer the fastest" compares two when the connection drops
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo a = proxy("a");
                final SharedConfig.ProxyInfo b = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "b", 443, SECRET, true));
                final SharedConfig.ProxyInfo w = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w", 443, SECRET, true));
                SharedConfig.proxyList.add(b);
                SharedConfig.proxyList.add(w);
                seed(Arrays.asList(a, b, w), metas(a, 60_000, 400, b, 60_000, 300, w, 60_000, 900));
                b.available = true;
                b.ping = 300;
                net("a", 500, 2_000);
                net("b", 400, 300);
                net("w", 30_000, -1);                                     // WEB proxies are checked one at a time: b waits for this one
                start(a, false);
                SharedConfig.proxyRotationTimeout = 0;                    // 5 s
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                at(1_000);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Collections.singletonList(w)), new ArrayList<>());
                at(2_000);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Collections.singletonList(a)), new ArrayList<>());
                at(2_100);
                net("a", 8_000, 2_000);
                at(2_600);
                expect(countLog("looks clearly faster") == 1, "b seems faster: both are asked again");
                state(2_700, P);
                state(11_000, C);
                expect(SharedConfig.currentProxy == a && countLog("auto-switch round ended: the current proxy answered") == 1, "the round keeps the one in use, which answers");
                at(140_000);
                ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(Arrays.asList(a, b)), new ArrayList<>());
                at(170_000);
                expect(SharedConfig.currentProxy == b, "b was never asked again, so it is not held against it: two minutes later it is taken");
                break;
            }
            case "no-network-in-the-middle-of-a-round": { // REVIEW R213: what the user has asked for waits for a sign of the network again
                final List<SharedConfig.ProxyInfo> all = working(40, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                screen(all, 0);
                ageWallClock(10 * 60_000L);
                at(60_000);
                for (int i = 0; i < 40; i++) net("p" + i, 10_000, -1);
                ProxyCheckScheduler.getInstance().recheck(all, new ArrayList<>());
                state(60_000, 2);
                state(400_000, P);                                        // a network again, but nothing gets through it
                at(425_000);                                              // the round has taken over the second tries, and has not got through them
                final int from = FileLog.lines.size();
                state(425_000, 2);
                at(499_000);
                final long left = FileLog.lines.stream().skip(from).filter(l -> l.contains("failed; a second try before it counts")).count();
                expect(left >= 10 && all.stream().noneMatch(p -> meta(p).failStreak > 0), "no failure without a network is a verdict (" + left + " were still to be asked)");
                for (int i = 0; i < 40; i++) net("p" + i, 500, 200 + i);
                state(500_000, C);
                at(540_000);
                expect(all.stream().allMatch(p -> p.available && !p.checking), "and all are Available after it");
                break;
            }
            case "the-second-look-gets-its-place": { // REVIEW R213: the proxy in use works after the outage, most of the others are blocked since
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                blocked(0, 99);
                state(60_000, P);
                at(82_500);                                               // 10 s, its check, the best eight; now the rest are asked
                for (int i = 1; i <= 20; i++) net("p" + i, 500, 200 + i);
                net("p0", 3_000, 2_900);
                at(120_000);
                expect(SharedConfig.currentProxy == all.get(0), "it is asked again at once, not behind the eighty that nobody needs any more, and kept");
                expect(countChecks(all.get(0)) >= 2, "(" + countChecks(all.get(0)) + " checks of it, " + ConnectionsManager.checks.size() + " in all)");
                break;
            }
            case "check-now-during-a-long-round": { // REVIEW R214: a list of a hundred, all but one dead; auto-switch goes through all of them
                final List<SharedConfig.ProxyInfo> all = working(100, 20 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                state(0, C);
                ageWallClock(10 * 60_000L);
                at(60_000);
                for (int i = 0; i < 100; i++) net("p" + i, i == 95 ? 500 : 10_000, i == 95 ? 300 : -1);
                state(60_000, P);
                at(94_000);                                               // 10 s, the one in use, eight, and now the rest
                screen(all, 8);
                at(95_000);
                final long[] answer = new long[1];
                ProxyCheckScheduler.getInstance().checkNow(all.get(95), ms -> answer[0] = AndroidUtilities.now);
                at(300_000);
                expect(answer[0] > 0 && answer[0] <= 106_000, "the user's Check Now is answered after " + (answer[0] - 95_000) / 1000.0 + " s");
                break;
            }
            case "a-blocked-list-on-a-quick-link": { // REVIEW R210: emulator run 51466465086: the list on screen is dead, Telegram is connected through another one
                final List<SharedConfig.ProxyInfo> all = working(50, 20 * 60_000L);
                blocked(2, 49);
                net("p1", 3_000, 2_900);                                  // works, slowly
                state(0, C);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(all, new ArrayList<>());
                while (!sch.isIdle() && AndroidUtilities.now < 600_000) at(AndroidUtilities.now + 500);
                expect(AndroidUtilities.now <= 126_000, "forty-eight that worked are silent, twice each: eight at a time all the way (" + AndroidUtilities.now / 1000.0 + " s)");
                expect(countLog("is the link still quick? asking " + ProxyCheckScheduler.tag(id(all.get(0)))) >= 1 && countLog("it is not") == 0,
                        "because the quick one was asked, not the slow one that answered last, and it still is quick");
                expect(countChecks(all.get(0)) <= 1 + 12, "once for each round of them at most (" + (countChecks(all.get(0)) - 1) + " times in twelve rounds)");
                break;
            }
            case "late-answers-between-the-silences": { // REVIEW R210: emulator run 51471417858: on GPRS a few get through, eight at once
                final List<SharedConfig.ProxyInfo> all = working(60, 60_000L);
                state(0, C);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.checkNow(all.get(0), null);                           // quick
                at(1_000);
                net("p0", 4_000, 3_900);                                  // from here on nobody is
                for (int i = 1; i < 60; i++) net("p" + i, i % 3 == 0 ? 7_000 : 10_000, i % 3 == 0 ? 6_900 : -1);
                sch.recheck(all, new ArrayList<>());
                at(25_000);
                expect(countLog("is the link still quick?") == 1 && countLog("it is not") == 1, "late answers are no sign that all is well: the question comes, and the proof is over");
                expect(countLog("checks at once from now on") > 0, "so fewer are checked at once");
                break;
            }
            case "the-link-has-just-become-slow": { // REVIEW R210: a quick answer a moment ago, and then the phone falls back to GPRS
                AppGlobalConfig.engine = true;
                final SharedLink gprs = new SharedLink(900, 1_500);
                final List<SharedConfig.ProxyInfo> all = mixedList(60, 0, gprs);
                final SharedLink lte = new SharedLink(20, 300);
                ConnectionsManager.link = lte;
                start(all.get(4), false);
                state(1_000, C);
                ProxyCheckScheduler.getInstance().checkNow(all.get(4), null); // 0.3 s: the link is proven for 3 minutes
                at(10_000);
                final List<SharedConfig.ProxyInfo> blocked = new ArrayList<>(); // five others that worked are not there any more: was that a sign?
                for (int i = 0; i < 5; i++) {
                    blocked.add(proxy("x" + i));
                    ProxyListsStore.meta(id(blocked.get(i)), true).lastCheckAt = REAL0 - 60_000;
                    lte.dead.add("x" + i);
                }
                ProxyCheckScheduler.getInstance().recheck(blocked, new ArrayList<>());
                at(40_000);
                expect(countLog("is the link still quick? asking") == 1 && countLog("it is not") == 0, "no: the one that proved it answers as quickly as before");
                ConnectionsManager.link = gprs;                           // but now: mobile data still, for all that Android says
                ProxyCheckScheduler.getInstance().recheck(all, rows);
                final int[] r = verdicts(all, gprs, 1_200_000);
                expect(countLog("is the link still quick? asking") >= 2 && countLog("it is not") == 1, "it is asked again, and does not");
                expect(r[0] == 0, "no working proxy is called Unavailable (" + r[0] + " of 60)");
                expect(r[1] > 0 && r[1] <= 220, "and all have their verdict (" + r[1] + " s)");
                break;
            }
            case "restore-while-the-list-updates": { // REVIEW R188: Restore must not be lost to an update that is running
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                start(x, false);
                final ProxyListsController c = ProxyListsController.getInstance();
                final String src = "https://example.com/list.txt";
                SimHttp.serve(src, twoProxies(""));
                SimHttp.etags.put(src, "\"v1\"");
                c.updateList("L1", false);
                at(2_000);
                expect(ProxyListsStore.membersOf("L1").size() == 2, "the list has its 2 proxies");
                final SharedConfig.ProxyInfo gone = ProxyListsController.members("L1").get(1);
                expect(ProxyListsController.deleteProxy(gone) != null && ProxyListsStore.membersOf("L1").size() == 1, "the user deletes one");
                DispatchQueue.delayMs.put("proxyListsQueue", 10_000L);     // a background update that takes 10 s
                c.updateList("L1", false);
                at(4_000);
                expect(c.isUpdating("L1"), "an update is running");
                ProxyListsController.restoreDeleted("L1");
                at(30_000);
                expect(ProxyListsStore.membersOf("L1").size() == 2, "Restore Deleted Proxies brings it back ("
                        + ProxyListsStore.membersOf("L1").size() + " proxies, requests " + SimHttp.requested.size() + ")");
                expect(!c.isUpdating("L1"), "and nothing is left running");
                // The same while an update that the user asked for runs: Update does not start another one then (R196).
                ProxyListsController.deleteProxy(ProxyListsController.members("L1").get(1));
                lastUserUpdate("L1", 12_000);
                DispatchQueue.delayMs.put("proxyListsUserQueue", 10_000L);
                expect(c.updateList("L1", true), "the user updates the list, on a slow link");
                at(34_000);
                ProxyListsController.restoreDeleted("L1");
                at(60_000);
                expect(ProxyListsStore.membersOf("L1").size() == 2 && !c.isUpdating("L1"), "Restore right after that brings the proxy back too ("
                        + ProxyListsStore.membersOf("L1").size() + " proxies)");
                break;
            }
            case "the-primary-replaces-a-mirrors-copy": { // REVIEW R185: after a mirror's update, the primary's content comes back
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                start(x, false);
                String primary = "https://example.com/primary.txt", mirror = "https://mirror.example.net/copy.txt";
                SimHttp.serve(primary, "#profile-mirror: " + mirror + "\n" + twoProxies(""));
                SimHttp.etags.put(primary, "\"v1\"");
                final ProxyListsController.Preview[] got = {null};
                ProxyListsController.getInstance().preview(org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(primary, null), (p, ex, pr) -> got[0] = p);
                at(2_000);
                final ListsState.ListInfo[] added = {null};
                ProxyListsController.getInstance().addPreviewed(got[0], (list, existed, problem, n) -> added[0] = list);
                at(4_000);
                ListsState.ListInfo l = added[0];
                expect(l != null && l.mirrors.equals(Arrays.asList(mirror)) && "\"v1\"".equals(l.etag), "added from the primary: its mirror and ETag learned");
                final int own = ProxyListsStore.membersOf(l.id).size();
                SimHttp.status.put(primary, 503);                // the primary is down; the mirror has an older copy
                SimHttp.serve(mirror, "tg://proxy?server=old.example&port=443&secret=dd00000000000000000000000000000009\n");
                ProxyListsController.getInstance().updateList(l.id, false);
                at(8_000);
                expect(ProxyListsStore.membersOf(l.id).size() == 1 && own == 2, "the update came from the mirror (" + own + " -> " + ProxyListsStore.membersOf(l.id).size() + ")");
                SimHttp.status.remove(primary);                  // the primary is back, its content unchanged since "v1"
                SimHttp.requested.clear();
                ProxyListsController.getInstance().updateList(l.id, false);
                at(12_000);
                expect(ProxyListsStore.membersOf(l.id).size() == own, "the next update brings the primary's own content back ("
                        + ProxyListsStore.membersOf(l.id).size() + " proxies, requests " + SimHttp.requested + ")");
                break;
            }
            case "what-the-user-waits-for-has-its-own-queue": { // REVIEW R184: never behind a background refresh
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());                // L1 was never updated: due at the app's start
                start(x, false);
                SimHttp.serve("https://example.com/list.txt", twoProxies("#profile-title: L1\n"));
                String other = "https://example.com/other.txt";
                SimHttp.serve(other, twoProxies("#profile-title: Other\n"));
                DispatchQueue.posted.clear();
                ProxyListsController.getInstance().onAppResumed();   // every due list refreshes in the background
                final ProxyListsController.Preview[] got = {null};
                ProxyListsController.getInstance().preview(
                        org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(other, null), (p, ex, pr) -> got[0] = p);
                at(5_000);
                expect(got[0] != null, "the sheet's list arrived");
                expect(ProxyListsController.getInstance().updateList("L1", true), "then Update Now on the refreshed list starts");
                at(10_000);
                expect(DispatchQueue.posted.equals(Arrays.asList("proxyListsQueue", "proxyListsUserQueue", "proxyListsUserQueue")),
                        "the refresh on the background queue; the sheet and Update Now on the user's (" + DispatchQueue.posted + ")");
                break;
            }
            case "what-the-user-waits-for-does-not-queue": { // REVIEW R201: two things the user waits for; one host is throttled
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                start(x, false);
                final ProxyListsController c = ProxyListsController.getInstance();
                final String slow = "https://example.com/list.txt", quick = "https://quick.example.net/other.txt";
                SimHttp.serve(slow, twoProxies("#profile-title: L1\n"));
                SimHttp.slowMs.put(slow, 55_000L);
                SimHttp.serve(quick, twoProxies("#profile-title: Other\n"));
                SimHttp.slowMs.put(quick, 500L);
                at(1_000);
                expect(c.updateList("L1", true), "the user taps Update; the list's host is throttled");
                at(3_000);
                final long[] came = {0};
                c.preview(org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(quick, null), (p, ex, pr) -> { if (p != null) came[0] = AndroidUtilities.now; });
                at(120_000);
                expect(came[0] > 0 && came[0] <= 4_000, "then opens a link to a list on another host: it does not wait for the first ("
                        + (came[0] == 0 ? "never" : (came[0] - 3_000) / 1000.0 + " s") + ")");
                expect(ProxyListsStore.membersOf("L1").size() == 2, "and the slow one arrives as well");
                break;
            }
            case "a-slow-host-holds-up-no-other-list": { // REVIEW R201: opened after a night; both lists are due, and all their proxies blocked
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo inUse = blackout(10).get(0);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 7 * 3_600_000L;
                SimHttp.serve("https://example.com/list.txt", twoProxies("#profile-title: L1\n"));
                SimHttp.slowMs.put("https://example.com/list.txt", 60_000L);  // its host is throttled: the whole minute
                SimHttp.status.put("https://example.com/list.txt", 503);
                secondDeadList(10, 7 * 3_600_000L);
                ProxyListsController.getInstance().onAppResumed();
                state(0, P);
                at(2_000);
                expect(ProxyListsStore.membersOf("L2").size() == 2, "the second list is here at once, not after the first one's minute ("
                        + ProxyListsStore.membersOf("L2").size() + " proxies)");
                final long found = untilSwitched(inUse, 600_000);
                expect(found > 0 && found <= 35_000, "and auto-switch is on one of its new proxies (" + (found == 0 ? "never" : "after " + (found + 2_000) / 1000 + " s") + ")");
                break;
            }
            case "an-early-update-of-two-lists": { // REVIEW R195, R201: nothing answers; the first list's host is throttled
                AppGlobalConfig.engine = true;
                final SharedConfig.ProxyInfo inUse = blackout(6).get(0);
                ProxyListsStore.get().list("L1").lastUpdatedAt = REAL0 - 20 * 60_000L;
                SimHttp.serve("https://example.com/list.txt", twoProxies("#profile-title: L1\n"));
                SimHttp.slowMs.put("https://example.com/list.txt", 60_000L);
                SimHttp.status.put("https://example.com/list.txt", 503);
                secondDeadList(2, 20 * 60_000L);
                ProxyListsController.getInstance().onAppResumed();
                state(0, P);
                final long found = untilSwitched(inUse, 600_000);
                expect(SimHttp.requested.size() == 2, "both are updated before their time (" + SimHttp.requested + ")");
                expect(found > 0 && found <= 45_000, "the second one's new proxies are not kept waiting (" + (found == 0 ? "never" : "after " + found / 1000 + " s") + ")");
                break;
            }
            case "many-lists-refresh-four-at-a-time": { // REVIEW R201: twenty due lists do not all start at once on a slow link
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                start(x, false);
                ProxyListsStore.get().list("L1").autoUpdate = false;
                for (int i = 0; i < 12; i++) {
                    final ListsState.ListInfo l = new ListsState.ListInfo();
                    l.id = "M" + i;
                    l.sourceType = "url";
                    l.sourceValue = "https://m" + i + ".example.net/list.txt";
                    ProxyListsStore.get().lists.add(l);
                    SimHttp.serve(l.sourceValue, "tg://proxy?server=m" + i + ".example.net&port=443&secret=dd000000000000000000000000000000c1\n");
                    SimHttp.slowMs.put(l.sourceValue, 10_000L);
                }
                at(1_000);
                ProxyListsController.getInstance().onAppResumed();
                at(2_000);
                expect(SimHttp.requested.size() == 4, "four at a time (" + SimHttp.requested.size() + ")");
                ProxyListsController.getInstance().removeList("M5");       // it waits for its turn
                expect(ProxyListsController.getInstance().updateList("M9", true), "Update Now on one that waits");
                at(2_500);
                expect(SimHttp.requested.size() == 5 && SimHttp.requested.get(4).contains("m9."), "that one starts at once (" + SimHttp.requested.size() + ")");
                at(12_000);
                expect(SimHttp.requested.size() == 9, "the next four when those are done, without the removed one (" + SimHttp.requested.size() + ")");
                at(60_000);
                expect(SimHttp.requested.size() == 11 && new HashSet<>(SimHttp.requested).size() == 11, "each once (" + SimHttp.requested.size() + ")");
                int here = 0;
                for (int i = 0; i < 12; i++) here += ProxyListsStore.membersOf("M" + i).size();
                expect(here == 11 && !ProxyListsController.getInstance().isUpdating("M9"), "all are here (" + here + ")");
                break;
            }
            case "a-closed-sheet-stops-its-download": { // REVIEW R182: closing the add sheet stops its download, not only drops it
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas());
                start(x, false);
                String url = "https://example.com/slow.txt";
                SimHttp.serve(url, twoProxies("#profile-title: Slow\n"));
                final boolean[] heard = {false};
                Runnable cancel = ProxyListsController.getInstance().preview(
                        org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(url, null), (p, ex, pr) -> heard[0] = true);
                cancel.run();                                    // the sheet closed before its download ran
                at(5_000);
                expect(SimHttp.requested.isEmpty(), "no request at all: the download was stopped, not only its result dropped (" + SimHttp.requested + ")");
                expect(!heard[0], "and the closed sheet hears nothing");
                final ProxyListsController.Preview[] got = {null};
                ProxyListsController.getInstance().preview(
                        org.telegram.utils.proxy.lists.ProxyListLink.ofUrl(url, null), (p, ex, pr) -> got[0] = p);
                at(10_000);
                expect(got[0] != null && SimHttp.requested.size() == 1, "a sheet opened after it downloads as usual (" + SimHttp.requested + ")");
                break;
            }
            case "a-list-added-right-after-a-sweep": { // REVIEW R181 (lab run 50791394287): a new user opens Proxy Settings, then adds a list
                SharedConfig.ProxyInfo x = proxy("x");
                seed(Arrays.asList(x), metas(x, 60_000, 150));     // x answered a minute ago: fresh, not checked again
                start(x, false);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                at(1_000);  // not at 0: elapsedRealtime is never 0 on a device, and the scheduler reads 0 as "never swept"
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));   // the screen opens: nothing to check
                at(2_000);
                expect(ConnectionsManager.checks.size() == 0, "the screen opens: x is fresh, nothing to check");
                at(11_000);
                java.util.List<SharedConfig.ProxyInfo> added = new java.util.ArrayList<>();
                for (int i = 0; i < 12; i++) added.add(proxy("n" + i));             // a list of 12 added 10 s later
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));   // its rows: the screen sweeps again
                at(41_000);
                int checked = 0;
                for (SharedConfig.ProxyInfo p : added) checked += countChecks(p) > 0 ? 1 : 0;
                expect(checked == 12, "every proxy of the new list is checked, not only the rows on screen (" + checked + "/12)");
                int before = ConnectionsManager.checks.size();
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));   // the rows change again, same proxies
                at(46_000);
                expect(ConnectionsManager.checks.size() == before, "the same proxies again within the window: nothing asked twice");
                break;
            }
            case "verdict-from-a-screen-check": { // round 12: a screen's check of the current proxy was running at the round
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 60_000, 200));
                net("a", 8_000, -1);
                net("b", 200, 200);
                net("c", 400, 350);                      // never checked: the screen asks it too, and it answers at 5.4 s
                start(a, false);
                state(0, P);
                at(5_000);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(12_900);
                expect(SharedConfig.currentProxy == a, "the round waits for a's answer (its screen check is running)");
                at(13_100);
                expect(SharedConfig.currentProxy == b, "that answer is the verdict (no second try for it): switched at 13 s");
                expect(countChecks(a) == 1, "a checked once");
                break;
            }
            case "results-shown-after-a-restart": { // round 12: the last checks show at once after the app starts again
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(a, b, c), metas(b, 60_000, 210, c, 60_000, -1));
                start(a, false); // a new process: "proxy_list" gave every proxy ping 0, so "Unavailable"
                expect(b.available && b.ping == 210, "b: Available, 210 ms, from its saved check (no new check)");
                expect(!c.available && c.ping == 0, "c: Unavailable, as its saved check");
                expect(!a.available, "a: never checked, as before");
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(3_000);
                expect(countChecks(b) == 0 && countChecks(c) == 0 && countChecks(a) == 1, "only a, never checked, is checked");
                break;
            }
            case "faster-checks-again-rarely": { // round 12: a slow proxy, a list of faster ones: one "check again" per 2 min
                SharedConfig.ProxyInfo a = proxy("a");
                List<SharedConfig.ProxyInfo> all = new ArrayList<>(Arrays.asList(a));
                for (int i = 0; i < 6; i++) {
                    SharedConfig.ProxyInfo p = proxy("p" + i);
                    all.add(p);
                    net("p" + i, 1_000 + 300L * i, 0);
                    seq("p" + i, 300, 900);              // fast at the screen's check, slow when checked again
                }
                seed(all, metas(a, 60_000, 900));        // a: 900 ms, checked a minute ago
                net("a", 500, 900);
                start(a, false);
                ProxyListsController.setSwitchToFastest(true);
                state(0, C);
                sweep(new java.util.ArrayList<>(SharedConfig.proxyList));
                at(20_000);
                expect(SharedConfig.currentProxy == a, "none was faster when checked again: a is kept");
                expect(countChecks(a) == 1, "a checked again once, not once per faster-looking proxy (" + countChecks(a) + ")");
                break;
            }
            case "blip-is-not-unstable": { // round 12, run 49175320708: a proxy change, a 3 s network loss, a reconnect
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), x = proxy("x");
                seed(Arrays.asList(a, b, x), metas(b, 60_000, 200, x, 60_000, 210));
                net("a", 1_500, 220);                     // a works
                start(x, false);
                SharedConfig.proxyRotationTimeout = 0;   // 5 s
                state(0, C);
                userSelects(1_000, a);                   // the user picks a: its connection starts over
                state(1_100, P);
                state(1_700, C);
                state(7_000, P);                         // the network goes away...
                state(7_100, N);
                state(11_000, P);                        // ...and comes back 4 s later
                state(11_250, C);
                state(15_500, P);                        // the transport reconnects once more after it
                state(16_100, C);
                at(40_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.sets == 0, "kept a: none of those drops is a's (switches: " + ConnectionsManager.sets + ")");
                expect(countLog("unstable") == 0, "never called unstable");
                // Three real drops of a settled connection still make it unstable (as unstable-proxy-replaced).
                state(60_000, P);
                state(62_000, C);
                state(80_000, P);
                state(82_000, C);
                state(100_000, P);
                state(102_000, C);
                at(120_000);
                expect(SharedConfig.currentProxy == b, "then three drops in a minute: left for b (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "delete-and-undo": { // round 12: Delete takes a proxy out of the app; Undo puts back all of it
                SharedConfig.ProxyInfo cur = proxy("cur"), a = proxy("a"), b = proxy("b"), m = proxy("m");
                seed(Arrays.asList(cur, a, b), metas(a, 60_000, 200));
                start(cur, false);
                ProxyListsController.setPinned(a, true);
                ProxyListsController.rename(a, "Fast A");
                ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                ProxyListsController.Deleted d = ProxyListsController.deleteProxy(a);
                expect(d != null && !SharedConfig.proxyList.contains(a), "a deleted from the app");
                expect(!ProxyListsStore.membersOf("L1").contains(id(a)) && l.deleted.contains(id(a)) && d.keptOutOfLists(),
                        "out of its list, and kept out of the list's updates");
                ProxyListsController.undoDelete(d);
                expect(SharedConfig.proxyList.indexOf(a) == 1, "Undo: a back, at its place in the app's list");
                expect(ProxyListsStore.membersOf("L1").contains(id(a)) && !l.deleted.contains(id(a)), "in its list again, not kept out");
                expect(ProxyListsController.isPinned(a) && "Fast A".equals(ProxyListsController.displayName(a, "L1")), "its pin and name back");
                expect(meta(a) != null && meta(a).lastGoodLatencyMs == 200, "its last check back");
                // m: only in My Proxies (reconcile puts it there), deleted and back; nothing kept out of a list.
                ProxyListsStore.reconcile();
                ProxyListsController.Deleted dm = ProxyListsController.deleteProxy(m);
                expect(dm != null && !dm.keptOutOfLists() && !SharedConfig.proxyList.contains(m), "m (My Proxies) deleted, no list keeps it out");
                ProxyListsController.undoDelete(dm);
                expect(ProxyListsStore.membersOf(ListMerger.MY_PROXIES).contains(id(m)), "Undo: m back in My Proxies");
                expect(ProxyListsController.deleteProxy(cur) == null && SharedConfig.proxyList.contains(cur), "the proxy in use is not deleted");
                break;
            }
            case "check-now-answers": { // round 13: "Check Now" says how the proxy answered, after a second try if needed
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d");
                seed(Arrays.asList(a, b, c, d), metas(b, 60_000, 300, c, 60_000, 300, d, 60_000, -1));
                net("b", 1_000, 240);
                net("c", 1_000, -1);
                net("d", 1_000, -1);
                start(a, false);
                final long[] got = {0, 0, 0};
                ProxyCheckScheduler.getInstance().checkNow(b, ms -> got[0] = ms);
                ProxyCheckScheduler.getInstance().checkNow(c, ms -> got[1] = ms);
                ProxyCheckScheduler.getInstance().checkNow(d, ms -> got[2] = ms);
                at(1_500);
                expect(got[0] == 240, "b: 240 ms, at once, although its last check was a minute old (" + got[0] + ")");
                expect(got[1] == 0 && c.checking, "c failed once (it did not fail before): no answer yet, its second try comes");
                expect(got[2] == -1, "d, known to fail, failed again: answered at once");
                at(8_000);
                expect(got[1] == -1 && countChecks(c) == 2, "c failed its second try too: -1 (" + got[1] + ")");
                break;
            }
            case "check-now-keeps-order": { // round 13: a "Check Now" answer leaves the rows where they are
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d");
                seed(Arrays.asList(a, b, c, d), metas(b, 60_000, 300, c, 60_000, 300, d, 60_000, 300));
                net("b", 1_000, 240);
                net("c", 2_000, 250);
                SEQ.put("d", new long[]{-1, 260}); // fails once (it did not fail before): a second try, which answers
                start(a, false);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                final org.telegram.utils.proxy.lists.CheckQueue.Priority sweep = org.telegram.utils.proxy.lists.CheckQueue.Priority.SWEEP;
                sch.checkNow(b, null);
                sch.request(c, sweep, true); // a check of another kind, already running when Check Now comes
                at(500);
                expect(c.checking && !sch.keepsOrder(c), "c: checked for the screen, its answer may re-sort");
                sch.checkNow(c, null); // joins the running check: no second check, and its answer is Check Now's
                sch.checkNow(d, null);
                at(1_500);
                expect(b.available && sch.keepsOrder(b), "b answered its Check Now: the order stays");
                at(9_000);
                expect(countChecks(c) == 1 && sch.keepsOrder(c), "c: one check, which answered the Check Now (" + countChecks(c) + ")");
                expect(countChecks(d) == 2 && d.available && sch.keepsOrder(d), "d: its second try answered, still Check Now's");
                sch.request(b, sweep, true); // later, a check of another kind
                at(9_500);
                expect(!sch.keepsOrder(b), "b: a screen check started, its answer may re-sort");
                at(12_000);
                expect(!sch.keepsOrder(b) && !sch.keepsOrder(a), "b answered the screen's check; a was never a Check Now");
                break;
            }
            case "checks-started-are-told": { // round 14: rows say "Checking" as soon as checks start
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d"), e = proxy("e");
                seed(Arrays.asList(a, b, c, d, e), metas(b, 60_000, 300, c, 60_000, 300, d, 60_000, 300, e, 60_000, 300));
                start(a, false);
                final int[] told = {0};
                NotificationCenter.getGlobalInstance().addObserver((id, account, extra) -> told[0]++, NotificationCenter.proxyChecksStarted);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(Arrays.asList(b, c, d, e), rows); // Test All
                expect(b.checking && c.checking && d.checking && e.checking, "all four Checking from the tap");
                at(200);
                expect(told[0] == 1, "the screens are told once for the four (" + told[0] + ")");
                sch.checkNow(c, null); // already being checked: nothing new to show
                at(400);
                expect(told[0] == 1, "c was Checking already: not told again (" + told[0] + ")");
                at(9_000);
                expect(!b.checking && !e.checking && told[0] == 1, "all answered");
                sch.checkNow(b, null);
                at(9_200);
                expect(b.checking && told[0] == 2, "a later Check Now: told again (" + told[0] + ")");
                break;
            }
            case "check-now-does-not-wait": { // round 15: Check Now starts at once while dead proxies hold the background
                AppGlobalConfig.engine = true;
                List<SharedConfig.ProxyInfo> all = new ArrayList<>();
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                all.add(a);
                for (int i = 0; i < 8; i++) {
                    all.add(proxy("dead" + i));
                    net("dead" + i, 10_000, -1); // the engine's 10 s, each
                }
                all.add(b);
                net("b", 300, 280);
                seed(all, metas());
                start(a, false);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sch.recheck(all.subList(1, 9), rows); // the eight dead ones, in the background: every slot of theirs
                at(1_000);
                final long[] got = {0};
                sch.checkNow(b, ms -> got[0] = ms);
                at(1_500);
                expect(got[0] == 280, "b answered 0.3 s after Check Now, while the eight dead ones still ran (" + got[0] + ")");
                expect(all.get(1).checking, "the dead ones were still being checked");
                break;
            }
            case "delete-several-and-undo": { // round 13: Delete of a selection, the proxy in use left, one Undo for all
                SharedConfig.ProxyInfo cur = proxy("cur"), a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(cur, a, b, c), metas(a, 60_000, 200, b, 60_000, 210));
                start(cur, false);
                ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                List<ProxyListsController.Deleted> deleted = ProxyListsController.deleteProxies(Arrays.asList(a, cur, b));
                expect(deleted.size() == 2 && SharedConfig.proxyList.contains(cur), "a and b deleted, the proxy in use kept");
                expect(!SharedConfig.proxyList.contains(a) && !SharedConfig.proxyList.contains(b) && l.deleted.size() == 2, "both out, and kept out of their list");
                ProxyListsController.undoDeletes(deleted);
                expect(SharedConfig.proxyList.indexOf(a) == 1 && SharedConfig.proxyList.indexOf(b) == 2 && SharedConfig.proxyList.indexOf(c) == 3,
                        "Undo: both back at their places (" + SharedConfig.proxyList + ")");
                expect(l.deleted.isEmpty() && ProxyListsStore.membersOf("L1").containsAll(Arrays.asList(id(a), id(b))), "in their list again");
                break;
            }
            case "save-to-my-proxies": { // round 13: a list's proxies saved to My Proxies stay when the list drops them
                SharedConfig.ProxyInfo cur = proxy("cur"), a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(cur, a, b), metas());
                start(cur, false);
                expect(!ProxyListsController.isInMyProxies(a), "a: only in its list");
                expect(ProxyListsController.saveToMyProxies(Arrays.asList(a, b)) == 2, "two saved");
                expect(ProxyListsController.saveToMyProxies(Arrays.asList(a)) == 0, "a again: already there");
                expect(ProxyListsController.isInMyProxies(a) && ProxyListsStore.membersOf("L1").contains(id(a)), "a in My Proxies and in its list");
                // The list drops a (an update without it): a stays, in My Proxies.
                ListMerger.Plan plan = ListMerger.planIds("L1", ProxyListsStore.membersOf("L1"), Arrays.asList(id(cur), id(b)),
                        ProxyListsStore.listsOfProxy(), ProxyListsStore.pinned(), id(cur));
                expect(plan.drop.contains(id(a)) && !plan.delete.contains(id(a)), "dropped from the list, not deleted (My Proxies has it)");
                break;
            }
            case "remove-unavailable": { // round 16 (H4): what "Remove unavailable" takes, and what it leaves
                SharedConfig.ProxyInfo cur = proxy("cur"), a = proxy("a"), b = proxy("b"), c = proxy("c"), d = proxy("d"), e = proxy("e"), f = proxy("f");
                // All answered 20 minutes ago (stale): checked again now. a answers; cur, b, c, d (pinned) and f are dead;
                // e was never checked and is not checked now.
                seed(Arrays.asList(cur, a, b, c, d, e, f), metas(cur, 20 * 60_000, 300, a, 20 * 60_000, 300, b, 20 * 60_000, 300,
                        c, 20 * 60_000, 300, d, 20 * 60_000, 300, f, 20 * 60_000, 300));
                net("a", 1_000, 250);
                for (String h : new String[]{"cur", "b", "c", "d", "f"}) net(h, 1_000, -1);
                start(cur, false);
                ProxyListsController.setPinned(d, true);
                final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
                sweep(new ArrayList<>(Arrays.asList(cur, a, b, c, d, f)));
                at(1_200);
                expect(ProxyListsController.unavailableIn("L1").isEmpty() && b.checking, "first failures wait for their second try: nothing to remove yet");
                at(20_000);
                expect(meta(b).failStreak == 1 && !b.available && !b.checking, "b failed twice in a row: one stored failure, Unavailable");
                expect(ProxyListsController.unavailableIn("L1").equals(Arrays.asList(b, c, f)),
                        "b, c and f are taken (" + ProxyListsController.unavailableIn("L1") + ")");
                expect(ProxyListsController.unavailableKept("L1") == 2, "cur (current) and d (pinned): Unavailable, but kept");
                sch.checkNow(f, null);
                expect(ProxyListsController.unavailableIn("L1").equals(Arrays.asList(b, c)), "f is being checked again: not taken meanwhile");
                c.available = true; // as if a check outside the scheduler had answered: its row says Available
                expect(ProxyListsController.unavailableIn("L1").equals(Arrays.asList(b)), "a row that says Available is never taken");
                c.available = false;
                at(40_000);
                ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                List<ProxyListsController.Deleted> removed = ProxyListsController.removeUnavailable("L1");
                expect(removed.size() == 3 && !SharedConfig.proxyList.contains(b) && !SharedConfig.proxyList.contains(c)
                        && !SharedConfig.proxyList.contains(f), "b, c and f removed: only in L1, they leave the app");
                expect(l.deleted.containsAll(Arrays.asList(id(b), id(c), id(f))) && removed.get(0).keptOutOfLists(), "L1 keeps them out of its updates");
                expect(!ProxyListsStore.membersOf("L1").contains(id(b)) && meta(b) == null, "saved: their memberships and metadata went with them");
                expect(SharedConfig.proxyList.containsAll(Arrays.asList(cur, a, d, e)), "current, working, pinned and never-checked stay");
                expect(ProxyListsController.unavailableIn("L1").isEmpty(), "nothing left to remove");
                ProxyListsController.undoDeletes(removed);
                expect(SharedConfig.proxyList.indexOf(b) == 2 && SharedConfig.proxyList.indexOf(c) == 3 && SharedConfig.proxyList.indexOf(f) == 6,
                        "Undo: back at their places (" + SharedConfig.proxyList + ")");
                expect(l.deleted.isEmpty() && ProxyListsStore.membersOf("L1").containsAll(Arrays.asList(id(b), id(c), id(f))), "in L1 again, not kept out");
                expect(meta(b) != null && meta(b).failStreak == 1, "and what is known of them");
                break;
            }
            case "remove-unavailable-scope": { // round 16: out of this list only; a proxy also elsewhere stays there
                SharedConfig.ProxyInfo cur = proxy("cur"), x = proxy("x"), y = proxy("y"), z = proxy("z");
                seed(Arrays.asList(cur, x, y), metas(x, 60_000, -1, y, 60_000, -1, z, 60_000, -1)); // z: in no list, so My Proxies
                start(cur, false);
                ProxyListsController.saveToMyProxies(Arrays.asList(x)); // x: in L1 and in My Proxies
                expect(ProxyListsController.unavailableIn("L1").equals(Arrays.asList(x, y)), "x and y: unavailable in L1");
                expect(ProxyListsController.anyAlsoElsewhere(Arrays.asList(x, y), "L1") && !ProxyListsController.anyAlsoElsewhere(Arrays.asList(y), "L1"),
                        "x is also in My Proxies; y is not");
                ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                List<ProxyListsController.Deleted> r1 = ProxyListsController.removeUnavailable("L1");
                expect(r1.size() == 2 && !SharedConfig.proxyList.contains(y) && SharedConfig.proxyList.contains(x), "y left the app; x stays");
                expect(!ProxyListsStore.membersOf("L1").contains(id(x)) && ProxyListsStore.membersOf(ListMerger.MY_PROXIES).contains(id(x)),
                        "x: out of L1, still in My Proxies");
                expect(l.deleted.containsAll(Arrays.asList(id(x), id(y))), "L1 keeps both out of its updates");
                expect(meta(x) != null && meta(x).failStreak == 1, "x keeps what is known of it");
                ProxyListsController.undoDeletes(r1);
                expect(SharedConfig.proxyList.indexOf(y) == 2 && ProxyListsStore.membersOf("L1").containsAll(Arrays.asList(id(x), id(y)))
                        && l.deleted.isEmpty(), "Undo: both back in L1");
                // From My Proxies: x is in L1 too, so it only leaves My Proxies; z, only there, leaves the app.
                final java.util.Set<SharedConfig.ProxyInfo> my = new java.util.HashSet<>(ProxyListsController.unavailableIn(ListMerger.MY_PROXIES));
                expect(my.equals(new java.util.HashSet<>(Arrays.asList(x, z))), "My Proxies: x and z (" + my + ")");
                List<ProxyListsController.Deleted> r2 = ProxyListsController.removeUnavailable(ListMerger.MY_PROXIES);
                expect(r2.size() == 2 && SharedConfig.proxyList.contains(x) && !SharedConfig.proxyList.contains(z), "x stays (L1 has it); z left the app");
                expect(ProxyListsStore.membersOf("L1").contains(id(x)) && !ProxyListsStore.membersOf(ListMerger.MY_PROXIES).contains(id(x)),
                        "x: in L1 only now");
                expect(!r2.get(0).keptOutOfLists() && !r2.get(1).keptOutOfLists() && l.deleted.isEmpty(), "My Proxies has no link: nothing kept out");
                ProxyListsController.undoDeletes(r2);
                expect(SharedConfig.proxyList.contains(z) && ProxyListsStore.membersOf(ListMerger.MY_PROXIES).containsAll(Arrays.asList(id(x), id(z))),
                        "Undo: both back in My Proxies");
                expect(ProxyListsController.removeUnavailable("nope").isEmpty(), "an unknown list: nothing");
                break;
            }
            case "curator-by-description": { // M5 (SPEC §7.2): the channel confirms the list in its description
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                telegram(chat(7, "Raydikalx"), null, null, "Our lists: https://example.com/list.txt and more", 0, null, null);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.CLAIMED, "before the check: a claim");
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && "about".equals(l.curatorVerifiedBy), "verified by its description");
                expect(ConnectionsManager.requests.equals(Arrays.asList("TL_contacts_resolveUsername", "TL_channels_getFullChannel")),
                        "two requests: the username, then the channel's description (" + ConnectionsManager.requests + ")");
                ListsState.ListInfo saved = savedList("L1");
                expect(saved != null && saved.curatorVerified && "Raydikalx".equals(saved.curatorChannel) && saved.curatorCheckedAt > 0, "and saved");
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(ConnectionsManager.requests.size() == 2, "not checked again within the day");
                break;
            }
            case "curator-by-pinned-button": { // the pinned post's button adds the list (a bot's Proxy List post)
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                String link = "tg://proxy?list=" + org.telegram.utils.proxy.lists.QueryParams.encode(l.sourceValue) + "&name=Fast";
                telegram(chat(7, "raydikalx"), null, null, "Proxies every day", 42, null, postWithButton("📡 PROXY LIST\nFast", link));
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && "pinned".equals(l.curatorVerifiedBy), "verified by the pinned post's button (" + l.curatorVerifiedBy + ")");
                expect(ConnectionsManager.requests.size() == 3 && "TL_channels_getMessages".equals(ConnectionsManager.requests.get(2)),
                        "the pinned post fetched (" + ConnectionsManager.requests + ")");
                break;
            }
            case "curator-not-confirmed": { // neither the description nor the pinned post: a claim, checked a day later
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                org.telegram.tgnet.TLRPC.Message post = new org.telegram.tgnet.TLRPC.Message();
                post.message = "Other list: https://example.com/other.txt";
                telegram(chat(7, "Raydikalx"), null, null, "Proxies: example.com/lists", 5, null, post);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.CLAIMED
                        && l.curatorCheckedAt > 0 && !l.curatorCheckFailed, "not confirmed: shown as a claim, and that is an answer");
                l.curatorCheckedAt -= org.telegram.utils.proxy.lists.CuratorCheck.RECHECK_MS;
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(ConnectionsManager.requests.size() == 6, "a day later: checked again (" + ConnectionsManager.requests + ")");
                break;
            }
            case "curator-before-login": { // no account: nothing is asked, the channel is a claim (§7.4)
                ListsState.ListInfo l = curatorList("Raydikalx", false);
                telegram(chat(7, "Raydikalx"), null, null, "example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                ProxyCuratorVerifier.getInstance().checkIfDue("L1");
                at(2_000);
                expect(ConnectionsManager.requests.isEmpty() && org.telegram.utils.proxy.lists.CuratorCheck.shown(l)
                        == org.telegram.utils.proxy.lists.CuratorCheck.Shown.CLAIMED, "no request; via @Raydikalx");
                UserConfig.activated = true; // logged in now: the next resume checks
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED, "then verified");
                break;
            }
            case "curator-failure-keeps-verdict": { // a flood wait or no network takes nothing away; tried again in an hour
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                telegram(chat(7, "Raydikalx"), null, null, "example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(l.curatorVerified, "verified first");
                l.curatorCheckedAt -= org.telegram.utils.proxy.lists.CuratorCheck.RECHECK_MS;
                telegram(chat(7, "Raydikalx"), null, new org.telegram.tgnet.TLRPC.TL_error(420, "FLOOD_WAIT_30"), null, 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && l.curatorCheckFailed, "a flood wait: still verified, the check marked as not finished");
                expect(!org.telegram.utils.proxy.lists.CuratorCheck.isDue(l, System.currentTimeMillis())
                        && org.telegram.utils.proxy.lists.CuratorCheck.isDue(l, System.currentTimeMillis() + org.telegram.utils.proxy.lists.CuratorCheck.RETRY_MS),
                        "tried again an hour later");
                telegram(chat(7, "Raydikalx"), null, null, null, 0, new org.telegram.tgnet.TLRPC.TL_error(-1000, "NETWORK"), null);
                l.curatorCheckedAt -= org.telegram.utils.proxy.lists.CuratorCheck.RETRY_MS;
                ProxyCuratorVerifier.getInstance().checkDue();
                at(6_000);
                expect(l.curatorVerified && l.curatorCheckFailed, "no network at the description: still verified");
                break;
            }
            case "curator-no-such-channel": { // Telegram's answer, not a failure: the claim stays a claim
                ListsState.ListInfo l = curatorList("NoSuchChannel", true);
                telegram(chat(7, "x"), null, new org.telegram.tgnet.TLRPC.TL_error(400, "USERNAME_NOT_OCCUPIED"), null, 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(!l.curatorVerified && !l.curatorCheckFailed && l.curatorCheckedAt > 0, "no such username: not verified, an answer");
                ListsState.ListInfo l2 = l;
                l2.providerChannel = "SomePerson";
                org.telegram.tgnet.TLRPC.TL_peerUser user = new org.telegram.tgnet.TLRPC.TL_peerUser();
                user.user_id = 9;
                telegram(null, user, null, null, 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(!l2.curatorVerified && "SomePerson".equals(l2.curatorChannel) && !l2.curatorCheckFailed, "a person, not a channel: not verified");
                // A group the app knows (not a channel), whose description would confirm: not a curator.
                l2.providerChannel = "SomeGroup";
                org.telegram.tgnet.TLRPC.Chat group = chat(11, "SomeGroup");
                group.channel = false;
                MessagesController.known.put("somegroup", group);
                telegram(group, null, null, "example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(6_000);
                expect(!l2.curatorVerified && "SomeGroup".equals(l2.curatorChannel), "a group, not a channel: not verified");
                break;
            }
            case "curator-changed-while-checking": { // a result for a channel the list no longer names is dropped
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                telegram(chat(7, "Raydikalx"), null, null, "example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(100);
                l.providerChannel = "Other"; // the list's update named another channel meanwhile
                telegram(chat(8, "Other"), null, null, "nothing here", 0, null, null);
                at(3_000);
                expect(!l.curatorVerified && "Other".equals(l.curatorChannel), "Raydikalx's verdict dropped; Other checked, not verified ("
                        + l.curatorChannel + ")");
                expect(ConnectionsManager.requests.size() == 4, "two checks (" + ConnectionsManager.requests + ")");
                break;
            }
            case "curator-by-post-and-cache": { // added from the channel's own post (§12.3); the app knew the channel
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                l.curatorPostedBy = "raydikalx";
                MessagesController.known.put("raydikalx", chat(7, "Raydikalx"));
                telegram(chat(7, "Raydikalx"), null, null, "no link here", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(l.curatorVerified && "post".equals(l.curatorVerifiedBy), "verified by its post");
                expect(ConnectionsManager.requests.equals(Arrays.asList("TL_channels_getFullChannel")), "a known channel is not resolved again ("
                        + ConnectionsManager.requests + ")");
                // A "min" chat (seen in a forward, without an access hash) is resolved first.
                org.telegram.tgnet.TLRPC.Chat min = chat(7, "Raydikalx");
                min.min = true;
                MessagesController.known.put("raydikalx", min);
                l.curatorCheckedAt -= org.telegram.utils.proxy.lists.CuratorCheck.RECHECK_MS;
                ProxyCuratorVerifier.getInstance().checkDue();
                at(4_000);
                expect(ConnectionsManager.requests.size() == 3 && "TL_contacts_resolveUsername".equals(ConnectionsManager.requests.get(1)),
                        "a min chat: resolved (" + ConnectionsManager.requests + ")");
                break;
            }
            case "curator-second-username": { // a channel with several usernames; the list names its second one (§7.2)
                ListsState.ListInfo l = curatorList("RaydikalxProxy", true);
                org.telegram.tgnet.TLRPC.Chat c = channel(7, "Raydikalx", "Raydikalx", "RaydikalxProxy");
                telegram(c, null, null, "Our lists: https://example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && "about".equals(l.curatorVerifiedBy), "verified: the list names one of the channel's usernames ("
                        + l.curatorVerified + ", " + l.curatorVerifiedBy + ")");
                break;
            }
            case "curator-cache-without-the-username": { // the app's cache maps the username to a channel that gave it up
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                org.telegram.tgnet.TLRPC.Chat old = chat(5, "Renamed");
                MessagesController.known.put("raydikalx", old); // stale: that channel is "Renamed" now
                telegram(chat(7, "Raydikalx"), null, null, "Our lists: https://example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(ConnectionsManager.requests.size() >= 1 && "TL_contacts_resolveUsername".equals(ConnectionsManager.requests.get(0)),
                        "the username is asked for, not taken from a cache entry without it (" + ConnectionsManager.requests + ")");
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED,
                        "and the channel that has it now confirms the list");
                break;
            }
            case "curator-cached-person-without-the-username": { // the cache maps it to a person who gave it up
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                org.telegram.tgnet.TLRPC.User person = new org.telegram.tgnet.TLRPC.User();
                person.id = 3;
                person.username = "SomeoneElse"; // had @Raydikalx before
                MessagesController.known.put("raydikalx", person);
                telegram(chat(7, "Raydikalx"), null, null, "Our lists: https://example.com/list.txt", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(ConnectionsManager.requests.size() >= 1 && "TL_contacts_resolveUsername".equals(ConnectionsManager.requests.get(0))
                        && org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED,
                        "asked for, and the channel that has it now confirms the list (" + ConnectionsManager.requests + ")");
                break;
            }
            case "card-in-a-post": { // M5 part 2 (H11, SPEC §12.1 to §12.3): which messages get a card, and who posted it
                String url = "https://example.com/fast.txt";
                String enc = org.telegram.utils.proxy.lists.QueryParams.encode(url);
                String link = "t.me/proxy?list=" + enc + "&name=Fast";
                channel(7, "Raydikalx", "Raydikalx");
                channel(8, "Some chat", "SomeGroup").megagroup = true;
                channel(9, "Private channel");

                MessageObject inChannel = textPost(peer("channel", 7), "New list: " + link + " enjoy");
                org.telegram.utils.proxy.lists.ProxyListLink l = ProxyListCards.linkOf(inChannel);
                expect(l != null && url.equals(l.value) && "Fast".equals(l.name), "a channel post with a list link gets a card");
                org.telegram.utils.proxy.lists.ProxyListCard.Poster p = ProxyListCards.posterOf(inChannel);
                expect(p != null && "Raydikalx".equals(p.username()), "posted by the channel");
                org.telegram.tgnet.TLRPC.WebPage w = ProxyListCards.webpage(inChannel);
                expect(w != null && "telegram_proxylist".equals(w.type) && "ProxyListCardSite".equals(w.site_name) && "Fast".equals(w.title)
                        && "ProxyListPostedBy(@Raydikalx) · example.com".equals(w.description),
                        "the card: its name, who posted it, the host (" + (w == null ? null : w.description) + ")");
                expect("PROXYLISTCARDADD".equals(ProxyListCards.buttonText(inChannel)), "its button: Add Proxy List");

                MessageObject noName = textPost(peer("channel", 7), "https://t.me/proxy?list=" + enc);
                w = ProxyListCards.webpage(noName);
                expect(w != null && "example.com".equals(w.title) && "ProxyListPostedBy(@Raydikalx)".equals(w.description),
                        "a link without a name: the host is the title (" + (w == null ? null : w.title + " / " + w.description) + ")");

                MessageObject bot = textPost(peer("channel", 7), "📡 PROXY LIST Fast");
                org.telegram.tgnet.TLRPC.Message withButton = postWithButton("📡 PROXY LIST Fast", "tg://proxy?list=" + enc + "&name=Fast");
                bot.messageOwner.reply_markup = withButton.reply_markup;
                expect(ProxyListCards.linkOf(bot) != null && "Raydikalx".equals(ProxyListCards.posterOf(bot).username()),
                        "a bot's post with a tg://proxy?list= button gets a card too");

                org.telegram.tgnet.TLRPC.Message textLink = new org.telegram.tgnet.TLRPC.Message();
                textLink.message = "Add our list";
                textLink.peer_id = peer("channel", 7);
                org.telegram.tgnet.TLRPC.TL_messageEntityTextUrl te = new org.telegram.tgnet.TLRPC.TL_messageEntityTextUrl();
                te.offset = 0; te.length = 12; te.url = "https://t.me/proxy?list=" + enc;
                textLink.entities.add(te);
                expect(ProxyListCards.linkOf(new MessageObject(textLink)) != null, "a text link (a word that links) gets a card");

                MessageObject inGroup = textPost(peer("channel", 8), link);
                expect(ProxyListCards.linkOf(inGroup) != null && ProxyListCards.posterOf(inGroup) == null
                        && "example.com".equals(ProxyListCards.webpage(inGroup).description),
                        "in a group: a card, but no poster (a group is not a curator)");
                expect(ProxyListCards.posterOf(textPost(peer("user", 3), link)) == null, "in a private chat: no poster");
                MessageObject privateChannel = textPost(peer("channel", 9), link);
                expect(ProxyListCards.posterOf(privateChannel) != null && ProxyListCards.posterOf(privateChannel).username() == null
                        && "ProxyListPostedBy(Private channel) · example.com".equals(ProxyListCards.webpage(privateChannel).description),
                        "a channel without a username: posted by its name, no evidence");

                MessageObject fwd = forwarded(textPost(peer("user", 3), link), peer("channel", 7));
                expect(ProxyListCards.posterOf(fwd) != null && "Raydikalx".equals(ProxyListCards.posterOf(fwd).username()),
                        "a forward: the channel it came from");
                expect(ProxyListCards.posterOf(forwarded(textPost(peer("channel", 7), link), peer("user", 3))) == null,
                        "a channel forwarding a person's post: no poster (the origin counts, not the channel)");
                expect(ProxyListCards.posterOf(forwarded(textPost(peer("channel", 7), link), null)) == null,
                        "a forward whose sender is hidden: no poster");
                expect(ProxyListCards.posterOf(forwarded(textPost(peer("user", 3), link), peer("channel", 8))) == null,
                        "a forward from a group: no poster");

                MessageObject other = textPost(peer("channel", 7), "https://example.org/news " + link);
                other.messageOwner.media = new org.telegram.tgnet.TLRPC.TL_messageMediaWebPage();
                other.messageOwner.media.webpage = new org.telegram.tgnet.TLRPC.TL_webPage();
                other.messageOwner.media.webpage.url = "https://example.org/news";
                expect(ProxyListCards.linkOf(other) == null, "a post with a preview of another link keeps it: no card");
                MessageObject own = textPost(peer("channel", 7), link);
                own.messageOwner.media = new org.telegram.tgnet.TLRPC.TL_messageMediaWebPage();
                own.messageOwner.media.webpage = new org.telegram.tgnet.TLRPC.TL_webPage();
                own.messageOwner.media.webpage.url = "https://t.me/proxy?list=" + enc + "&name=Fast";
                expect(ProxyListCards.linkOf(own) != null, "a server preview of the list link itself gives way to the card");
                MessageObject pending = textPost(peer("channel", 7), link);
                pending.messageOwner.media = new org.telegram.tgnet.TLRPC.TL_messageMediaWebPage();
                pending.messageOwner.media.webpage = new org.telegram.tgnet.TLRPC.TL_webPagePending();
                expect(ProxyListCards.linkOf(pending) != null, "a preview still loading: the card");

                MessageObject photo = textPost(peer("channel", 7), link);
                photo.type = MessageObject.TYPE_PHOTO;
                MessageObject sponsored = textPost(peer("channel", 7), link);
                sponsored.sponsored = true;
                MessageObject restricted = textPost(peer("channel", 7), link);
                restricted.isRestrictedMessage = true;
                MessageObject hidden = textPost(peer("channel", 7), link);
                hidden.linksHidden = true;
                expect(ProxyListCards.linkOf(photo) == null && ProxyListCards.linkOf(sponsored) == null
                        && ProxyListCards.linkOf(restricted) == null && ProxyListCards.linkOf(hidden) == null,
                        "no card on a photo's caption, an ad, a restricted message, or hidden links");
                expect(ProxyListCards.linkOf(textPost(peer("channel", 7), "https://t.me/proxy?list=" + org.telegram.utils.proxy.lists.QueryParams.encode("https://t.me/Raydikalx"))) == null,
                        "a channel source (E1) stays a plain link");
                expect(ProxyListCards.linkOf(textPost(peer("channel", 7), "https://t.me/proxylist?url=" + enc + "&name=Fast")) == null,
                        "REVIEW R176: the withdrawn t.me/proxylist form is @proxylist's link (a username someone bought): no card");
                expect(ProxyListCards.linkOf(textPost(peer("channel", 7), "https://t.me/proxy?server=p1.example.com&port=443&secret=dd000000000000000000000000000000a1&list=" + enc)) == null,
                        "one proxy that names its list is a proxy: no card");
                MessageObject broken = textPost(peer("channel", 7), link);
                broken.messageOwner.entities.get(0).length = 10_000;
                expect(ProxyListCards.linkOf(broken) == null, "an entity past the text's end is skipped");
                expect(ProxyListCards.linkOf(null) == null && ProxyListCards.posterOf(null) == null && ProxyListCards.webpage(null) == null,
                        "no message, no card");
                break;
            }
            case "card-adds-and-verifies-by-post": { // tap, the sheet's download, add: verified by the post (§12.3)
                String url = "https://example.com/fast.txt";
                SimHttp.serve(url, twoProxies("#profile-title: Fast\n#profile-channel: raydikalx\n"));
                UserConfig.activated = true;
                org.telegram.tgnet.TLRPC.Chat ch = channel(7, "Raydikalx", "Raydikalx");
                MessagesController.known.put("raydikalx", ch);
                telegram(ch, null, null, "Proxies every day", 0, null, null); // its description does not confirm the list
                MessageObject post = textPost(peer("channel", 7), "tg://proxy?list=" + org.telegram.utils.proxy.lists.QueryParams.encode(url));
                expect(ProxyListCards.webpage(post) != null && SimHttp.requested.isEmpty() && ConnectionsManager.requests.isEmpty(),
                        "drawing the card asks for nothing (§12.1)");
                ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), post);
                expect(org.telegram.ui.Components.ProxyListAddSheet.opened.size() == 1, "a tap opens the add sheet");
                org.telegram.utils.proxy.lists.ProxyListLink link = (org.telegram.utils.proxy.lists.ProxyListLink) org.telegram.ui.Components.ProxyListAddSheet.opened.get(0)[0];
                org.telegram.utils.proxy.lists.ProxyListCard.Poster poster = (org.telegram.utils.proxy.lists.ProxyListCard.Poster) org.telegram.ui.Components.ProxyListAddSheet.opened.get(0)[1];
                expect(link != null && url.equals(link.value) && poster != null && "Raydikalx".equals(poster.username()), "with the link and who posted it");
                final ProxyListsController.Preview[] got = new ProxyListsController.Preview[1];
                ProxyListsController.getInstance().preview(link, (pv, ex, pr) -> got[0] = pv);
                at(1_000);
                expect(got[0] != null && got[0].count() == 2 && "raydikalx".equals(got[0].declaredChannel()),
                        "the sheet's download: 2 proxies; the list names @raydikalx (" + (got[0] == null ? null : got[0].declaredChannel()) + ")");
                expect(poster.confirms(got[0].declaredChannel()), "so the sheet says Curated by, with a check");
                final ListsState.ListInfo[] added = new ListsState.ListInfo[1];
                ProxyListsController.getInstance().addPreviewed(got[0], poster, (list, existed, problem, n) -> added[0] = list);
                at(3_000);
                ListsState.ListInfo l = added[0];
                expect(l != null && "raydikalx".equals(l.curatorPostedBy), "added, the post kept as evidence (" + (l == null ? null : l.curatorPostedBy) + ")");
                expect(l != null && org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && "post".equals(l.curatorVerifiedBy), "the check after the add: verified by the post (" + (l == null ? null : l.curatorVerifiedBy) + ")");
                expect(ConnectionsManager.requests.equals(Arrays.asList("TL_channels_getFullChannel")),
                        "one request: the channel, which the app knows (" + ConnectionsManager.requests + ")");
                ListsState.ListInfo saved = l == null ? null : savedList(l.id);
                expect(saved != null && "raydikalx".equals(saved.curatorPostedBy) && saved.curatorVerified, "and saved");
                expect("PROXYLISTOPEN".equals(ProxyListCards.buttonText(post)), "the card says Open List now");
                ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), post);
                expect(org.telegram.ui.ActionBar.BaseFragment.presented.size() == 1 && l != null
                        && l.id.equals(((org.telegram.ui.ProxyListActivity) org.telegram.ui.ActionBar.BaseFragment.presented.get(0)).listId)
                        && org.telegram.ui.Components.ProxyListAddSheet.opened.size() == 1, "and opens the list, no sheet");
                expect(SimHttp.requested.equals(Arrays.asList(url)), "one download in all: the sheet's, which the add used (" + SimHttp.requested + ")");
                break;
            }
            case "card-evidence-for-a-list-you-have": { // a card for a list already added: its post counts (§12.3)
                ListsState.ListInfo l = curatorList("Raydikalx", true);
                org.telegram.tgnet.TLRPC.Chat ch = channel(7, "Raydikalx", "Raydikalx");
                channel(11, "Reposter", "Reposter");
                MessagesController.known.put("raydikalx", ch);
                telegram(ch, null, null, "Proxies every day", 0, null, null);
                ProxyCuratorVerifier.getInstance().checkDue();
                at(2_000);
                expect(org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.CLAIMED,
                        "first: not confirmed by the description or a pinned post");
                String link = "https://t.me/proxy?list=" + org.telegram.utils.proxy.lists.QueryParams.encode(l.sourceValue);
                ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), textPost(peer("channel", 11), link));
                at(4_000);
                expect("Reposter".equals(l.curatorPostedBy) && org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.CLAIMED,
                        "another channel's card: kept, but it confirms nothing (" + l.curatorPostedBy + ")");
                int before = ConnectionsManager.requests.size();
                expect(ProxyListCardsOpens(textPost(peer("channel", 7), link)), "the curator's own card opens the list");
                at(6_000);
                expect("Raydikalx".equals(l.curatorPostedBy) && org.telegram.utils.proxy.lists.CuratorCheck.shown(l) == org.telegram.utils.proxy.lists.CuratorCheck.Shown.VERIFIED
                        && "post".equals(l.curatorVerifiedBy), "and checked at once: verified by the post (" + l.curatorVerifiedBy + ")");
                expect(ConnectionsManager.requests.size() == before + 1, "with one request (" + ConnectionsManager.requests + ")");
                ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), textPost(peer("channel", 11), link));
                at(8_000);
                expect("Raydikalx".equals(l.curatorPostedBy) && ConnectionsManager.requests.size() == before + 1,
                        "a reposter's card later does not replace the curator's evidence, and asks nothing");
                ProxyListCards.open(new org.telegram.ui.ActionBar.BaseFragment(), textPost(peer("channel", 7), link));
                at(10_000);
                expect(ConnectionsManager.requests.size() == before + 1, "the same card again: no new check");
                break;
            }
            case "list-link-carries-a-proxy": { // REVIEW R177 (SPEC §3): Share List Link never makes t.me/proxy without a server
                SharedConfig.ProxyInfo s5 = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.SOCKS5, "s5", 1080, "", true));
                SharedConfig.proxyList.add(s5);
                SharedConfig.ProxyInfo web = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.WEB, "w.example", 0, SECRET, true));
                SharedConfig.proxyList.add(web);
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b"), c = proxy("c");
                seed(Arrays.asList(s5, web, a, b, c), metas());
                ListsState.ListInfo l = ProxyListsStore.get().list("L1");
                l.title = "Fast list";
                String head = "list=https%3A%2F%2Fexample.com%2Flist.txt&name=Fast%20list";
                String none = ProxyListsController.listShareLink(l);
                expect(("tg://proxy?" + head).equals(none), "no proxy answered yet: tg://proxy?list=…, no https without a server (" + none + ")");
                s5.available = true; s5.ping = 10;
                web.available = true; web.ping = 20;
                b.available = true; b.ping = 80;
                c.available = true; c.ping = 40;
                String carried = ProxyListsController.listShareLink(l);
                expect(("https://t.me/proxy?" + head + "&server=b&port=443&secret=" + SECRET).equals(carried),
                        "the list first, its title, then the first MTProxy in the list's order that answered (b; not the faster c, the SOCKS5 s5 or the WEB proxy): " + carried);
                org.telegram.utils.proxy.lists.ProxyListLink back = org.telegram.utils.proxy.lists.ProxyListLink.parse(carried);
                expect(back != null && l.sourceValue.equals(back.value) && "Fast list".equals(back.name) && "b".equals(back.proxy.server),
                        "and it reads back as the list, carrying b");
                org.telegram.utils.proxy.lists.ProxyLink asProxy = org.telegram.utils.proxy.lists.ProxyLink.parse(carried);
                expect(asProxy != null && "b".equals(asProxy.server) && asProxy.name == null,
                        "to a client without lists it is b's proxy link, without the list's title as its name");
                a.available = false; a.ping = 50; // its last check failed (an older ping stays)
                expect(ProxyListsController.listShareLink(l).contains("&server=b&"), "a proxy whose last check failed is not carried");
                a.available = true; a.ping = 0; // answered "available" but no ping: not a proof
                expect(ProxyListsController.listShareLink(l).contains("&server=b&"), "a proxy without a ping is not carried");
                a.ping = 300;
                expect(ProxyListsController.listShareLink(l).contains("&server=a&"), "once a answers, a: the list's first");
                l.title = "Ali's (fast)!";
                String named = ProxyListsController.listShareLink(l);
                expect(named.contains("&name=Ali%27s%20%28fast%29%21&server=a&"), "R178: the title encoded, nothing that ends a link (" + named + ")");
                l.personal = true;
                expect(ProxyListsController.listShareLink(l) == null, "a personal list is never shared by its address");
                l.personal = false;
                l.gate = "MEMBERS";
                expect(ProxyListsController.listShareLink(l) == null, "nor a members-only list");
                l.gate = "OPEN";
                l.sourceType = null; l.sourceValue = null;
                expect(ProxyListsController.listShareLink(l) == null, "nor a list of one's own, which has no address");
                break;
            }
            case "share-link-carries-the-list": { // M5 (SPEC §2, §5.7): list= from an open list; channel= only when verified
                ListsState.ListInfo l = curatorList("Raydikalx", false);
                SharedConfig.ProxyInfo a = SharedConfig.proxyList.get(0);
                String base = a.settings.getLink();
                String plain = ProxyListsController.shareLink(a, "L1");
                String enc = "list=https%3A%2F%2Fexample.com%2Flist.txt";
                expect(plain.equals(base + "&" + enc), "an open list: its address goes with the link (" + plain + ")");
                ProxyListsController.rename(a, "Fast A");
                String named = ProxyListsController.shareLink(a, "L1");
                expect(named.equals(base + "&" + enc + "&name=Fast%20A"), "the name after it, encoded (" + named + ")");
                ProxyListsController.rename(a, "Ali's (fast)!");
                String quoted = ProxyListsController.shareLink(a, "L1");
                expect(quoted.equals(base + "&" + enc + "&name=Ali%27s%20%28fast%29%21"), "R178: ' ( ) ! encoded too (" + quoted + ")");
                expect("Ali's (fast)!".equals(org.telegram.utils.proxy.lists.ProxyLink.findAll("(" + quoted + ")", 2).get(0).name),
                        "and Paste Links reads the whole name back, also from inside brackets");
                expect(ProxyListsController.linkWithName(a, "Ali's (fast)!").equals(base + "&name=Ali%27s%20%28fast%29%21"),
                        "R178: the same in a proxy's own link with its name");
                ProxyListsController.rename(a, "Fast A");
                org.telegram.utils.proxy.lists.CuratorCheck.applyResult(l, "Raydikalx", l.sourceValue, "about", 1L);
                String verified = ProxyListsController.shareLink(a, "L1");
                expect(verified.equals(base + "&" + enc + "&name=Fast%20A&channel=Raydikalx"), "a verified curator: channel= last (" + verified + ")");
                expect(ProxyListsController.linksText(java.util.Arrays.asList(a), "L1").equals(verified), "the selection's links: the same link");
                expect(ProxyListsController.shareLink(a, ListMerger.MY_PROXIES).equals(base + "&name=Fast%20A")
                        && ProxyListsController.shareLink(a, null).equals(base + "&name=Fast%20A"), "from My Proxies: the name only");
                l.personal = true; // a personal list (a bot's token in its address) is never shared by reference
                expect(ProxyListsController.shareLink(a, "L1").equals(base + "&name=Fast%20A"), "a personal list: no list=, no channel=");
                l.personal = false;
                l.gate = "MEMBERS";
                expect(!ProxyListsController.shareLink(a, "L1").contains("list="), "a members-only list: no list=");
                expect(ProxyListsController.linksText(java.util.Arrays.asList(a), "L1").contains("&name=Fast%20A")
                        && !ProxyListsController.linksText(java.util.Arrays.asList(a), "L1").contains("list="), "the selection's links follow the same rule");
                break;
            }
            case "stable-connection": {
                SharedConfig.ProxyInfo a = proxy("a"), b = proxy("b");
                seed(Arrays.asList(a, b), metas(b, 60_000, 100));
                start(a, false);
                state(0, C);
                at(600_000);
                expect(SharedConfig.currentProxy == a && ConnectionsManager.checks.isEmpty(), "10 minutes connected: nothing happens");
                break;
            }
            default:
                return false;
        }
        return true;
    }
}
