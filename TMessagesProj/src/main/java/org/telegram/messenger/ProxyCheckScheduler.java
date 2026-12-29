package org.telegram.messenger;

import android.os.SystemClock;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckAnswer;
import org.telegram.utils.proxy.lists.CheckPace;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyHealth;
import org.telegram.utils.proxy.lists.ProxyLink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Proxy Lists (SPEC §5.4): every proxy check of the proxy screen and of failover goes through here.
 * Failover first, then rows the user sees, then sweeps; at most 4 at once (tgnet runs 4 proxy connections,
 * Defines.h PROXY_CONNECTIONS_COUNT), or 8 with tgnet's MTProto engine, where each check is its own session (REVIEW
 * R118), and fewer on a link too slow for them ({@link CheckPace}, REVIEW R189); WEB proxies one at a time. Results
 * set the same ProxyInfo fields as before and are also kept on wall-clock time (R24), so they survive restarts and
 * feed the failover order. UI thread only.
 * <p>
 * Round 12 (the owner: "I leave the screen, come back, and it tests all of them again"; "proxies shown as Unavailable
 * connect fine"):
 * <ul>
 *   <li>The proxy screens reuse a result for 15 minutes ({@link CheckQueue#STALE_MS}), across restarts; failover
 *   still wants results younger than 2 minutes.</li>
 *   <li>A proxy that did not fail its last check gets a second try before it is shown as Unavailable, and the second
 *   try waits until the network has shown it works (another check answered, or Telegram is connected). One lost
 *   answer, or a moment without network, no longer marks a working proxy Unavailable.</li>
 *   <li>Checks that auto-switch runs while the connection is in trouble never count against a proxy: their failures
 *   show, but are not stored (a stalled network fails them all). Their answers count as any other.</li>
 *   <li>Waiting for the network has an end (REVIEW R192): when nothing else would show that it works, a few proxies are
 *   asked for that ({@link #lookForTheNetwork}; an answer is that proxy's second try as well, R199), and a row whose
 *   second try still waits after {@link #UNCONFIRMED_MS} shows its failure, not stored, instead of "Checking".</li>
 *   <li>When Telegram cannot get through the proxy in use, results from before that say little, however young they are
 *   (REVIEW R200): a proxy screen that is open asks that proxy again; once it has failed, those on screen; and when they
 *   all fail, the others ({@link #isOutOfDate}), so that {@link #fastestOf} offers one that works now.</li>
 *   <li>A proxy answers every check, and Telegram's connection through it falls silent again and again (REVIEW R250). So
 *   auto-switch and Check Now ask until that would show ({@link CheckAnswer#HOLD_QUESTIONS}), and so does the app, by itself, of
 *   the fastest ones that a proxy screen shows ({@link #proveTheFastest}). Those whose connection breaks off come last.</li>
 * </ul>
 */
public final class ProxyCheckScheduler implements NotificationCenter.NotificationCenterDelegate {

    /**
     * A check normally answers within seconds (WEB: at most 10 s + 20 s, WebProxyConnectionTester). The native
     * client can, rarely, never answer (ConnectionsManager.cpp checkProxyInternal: no proxy connection and no PFS):
     * after this long the slot is freed without counting a failure, and a late answer is ignored.
     */
    private static final long WATCHDOG_MS = 60_000;
    /**
     * On a link that has just been quick, a proxy that is not known to work has this long for its first answer (REVIEW R252): the time that
     * tgnet's own connection waits. On ordinary networks 0.2 % of the proxies that work needed more. The engine's 10 s are for the others.
     */
    private static final int IMPATIENT_MS = 5_000;
    /** An answer over Telegram's own connection that took longer may have come after a reconnection, and says nothing about a ping. */
    private static final long OVER_THE_CONNECTION_MS = 10_000;
    /** Telegram's own connection has answered, and this long after that the check of the proxy in use still has no end: then that answer counts. */
    private static final long WITNESSED_MS = 20_000;
    /** The screen asks for a sweep on every change of its rows: one pass over the proxies per this time is enough. */
    private static final long SWEEP_DEBOUNCE_MS = 30_000;
    /** A second try comes at least this long after the first failure (a lost packet, a moment without network). */
    private static final long RETRY_DELAY_MS = 5_000;
    /** While second tries wait for the network and other checks run, they are looked at again this often. */
    private static final long RETRY_POLL_MS = 10_000;
    /** A second try that has waited this long for a sign of the network: its row shows the failure meanwhile (R192). */
    private static final long UNCONFIRMED_MS = 20_000;
    /** The gap between two looks for the network ({@link #lookForTheNetwork}): this, then twice, then three times as long. */
    private static final long LOOK_GAP_MS = 20_000;
    /** So long until Telegram has noticed that nothing comes any more: only then "connected" says that a proxy failed by itself (R244). */
    private static final long NOTICE_MS = 10_000;
    /** The question whether the network works is not asked twice within the engine's time for a check (R216). */
    private static final long SIGN_MS = 10_000;
    /**
     * An answer says that the network works, and that it did so long before the check that was answered began. (Its time is that of the
     * whole check: 98 % in the median of 1,875, the connection included.)
     */
    private static final long JUST_BEFORE_MS = 2_000;
    /**
     * An answer that took this long, a third of the time a check has (without the engine that is half of this): the link is
     * slow, or the network was away for a part of it. And so near to it a failure may be a mistake (R227): that is longer than a
     * check takes, as such an answer may have been what the check had waited for.
     */
    private static final long LONG_MS = 3_500;
    private static final long NEAR_MS = 15_000;
    /** A proxy that has failed so often in a row is dead, however slow the link is (R227). */
    private static final int SURELY_DEAD = 3;
    /** So many other checks at once can be too much for a link (R227). */
    private static final int COMPANY = 2;
    /** When so many in a row have been asked once more in vain, the others are dead as well (R227). */
    private static final int MOST_IN_VAIN = 8;
    private static final long NEVER = Long.MIN_VALUE / 4;
    /** So many proxies are asked at each look: where most of a list is blocked, one alone would often be a blocked one. */
    private static final int LOOK_AT = 3;
    /** A failed check says something about its proxy if the network had been seen working for this long by then (R193). */
    private static final long NETWORK_PROOF_MS = 3_000;
    /** Telegram has been after the proxy in use for this long: what that proxy answered before does not count (R200). */
    private static final long IN_VAIN_MS = 10_000;
    /** The screens check a proxy again this long after a failure that was not stored. */
    private static final long UNSTORED_REUSE_MS = 60_000;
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

    /** With the engine: fewer checks at once while the link cannot carry eight (REVIEW R189). tgnet itself runs 4. */
    private final CheckPace pace = engineMode() ? new CheckPace(CheckQueue.MAX_IN_FLIGHT_ENGINE) : null;
    // Round 15: with the engine, failover and Check Now have a few slots of their own beyond the background's.
    private final CheckQueue queue = pace != null
            ? new CheckQueue(CheckQueue.MAX_IN_FLIGHT_ENGINE, CheckQueue.URGENT_EXTRA_ENGINE, pace)
            : new CheckQueue(CheckQueue.MAX_IN_FLIGHT);
    /** The kind of network (Wi-Fi, mobile data, roaming) the pace was learned on. */
    private int paceNetwork = -1;
    private final Runnable pumpAgain = this::pump;
    /**
     * What a screen asks for starts this much later: it asks for all proxies when it opens, before its rows are drawn, and
     * then for the rows, one by one. Those must be in the queue when the places are given (REVIEW R206).
     */
    private static final long START_DELAY_MS = 50;
    private boolean pumpPosted;
    private final Runnable pumpSoon = () -> {
        pumpPosted = false;
        pump();
    };
    /**
     * Proxies are checked once per identity. Editing can leave two ProxyInfo objects with the same settings; both
     * get the result, as both did before (otherwise one would show "checking" for ever).
     */
    private final Map<String, List<SharedConfig.ProxyInfo>> pending = new HashMap<>();
    private final Map<String, Integer> tokens = new HashMap<>();
    private int nextToken;
    /** Elapsed time of the last sweep of the screens (debounce only: what is checked follows each proxy's own age). */
    private long lastSweepAt;
    /** Identities the current sweep window (SWEEP_DEBOUNCE_MS) asked for (R181). */
    private final Set<String> sweptIds = new HashSet<>();
    private boolean savePending;
    /** Elapsed time of the last check that answered: the network worked then. */
    private long lastAnswerAt = -1;
    /** The checks that failed since then (R195). */
    private int failedInARow;

    /** A failure waiting for its second try: when it failed (elapsed), who asked, and the rows waiting for it. */
    private static final class Retry {
        final long failedAt;
        CheckQueue.Priority priority; // the highest anybody asked with, also while it waits (R197)
        final List<SharedConfig.ProxyInfo> infos;
        boolean shown; // its rows show the failure, and no longer say Checking (R192)
        boolean last;  // it was the last try: the failure stands, if the network turns out to have worked (R216); an appeal's last turn (R227)
        boolean connected; // Telegram was, all the while: then it stands if that connection holds for a little longer (R244)
        boolean unasked;   // DNS was silent all the time: it has one more try, whatever else worked (R246)
        int looks;      // how often it has been asked whether the network works (R192)
        boolean asked;  // once more, by itself (R227)
        boolean doubtful; // an answer took long about when it failed, or others were silent as well and nobody answered (R227)
        int failures;     // in a row, before this one, and when it last answered (R227)
        long lastOkAt;

        Retry(long failedAt, CheckQueue.Priority priority, List<SharedConfig.ProxyInfo> infos) {
            this.failedAt = failedAt;
            this.priority = priority;
            this.infos = infos;
        }
    }

    private final Map<String, Retry> retries = new HashMap<>();
    /**
     * Who but auto-switch asked for a check that is queued or runs, with their highest priority. When auto-switch has asked for
     * it as well, a failure is its own, not stored and with no second try; for the others it is a first failure like any
     * other (REVIEW R212: a Test All met auto-switch's candidates in an outage, and they said Unavailable for minutes after it).
     */
    private final Map<String, CheckQueue.Priority> othersAsked = new HashMap<>();
    /** Ids whose running or queued check is the second try. */
    private final Set<String> secondTries = new HashSet<>();
    /**
     * Failures that are not stored (auto-switch's): {wall time, elapsed time, how many in a row}. Auto-switch decides on them for 2
     * minutes; the screens show them, and check such a proxy again once it is a minute old.
     */
    private final Map<String, long[]> unstoredFailures = new HashMap<>();
    private final Runnable retryPoll = this::dispatchRetries;
    /** Elapsed time retryPoll runs at; 0: it does not. */
    private long retryPollAt;
    /** The proxy that answered last, and the looks for the network since then (R192). */
    private ProxySettings lastAnswered;
    private int looks;
    private long nextLookAt;
    /**
     * The proxy whose quick answer was the last to prove the link (CheckPace), and whether it has been asked for another one:
     * when several that had worked are silent, they have been blocked, or the link is not what it was (REVIEW R210).
     */
    private ProxySettings provenBy;
    private boolean proofAsked;
    private final Runnable proofOver = () -> {
        proofAsked = false;
        disprove();
    };
    /** Since when a proxy has been asked for the sign that the network works; NEVER: none is (R216). */
    private long signAskedAt = NEVER;
    /** The last answer shows that the network had worked since about then (elapsed). */
    private long workedFrom = NEVER;
    /** The proxies that have had one more try because of an outage. If that fails as well, any sign will do, so that it ends. */
    private final Set<String> oneMoreTry = new HashSet<>();
    /**
     * Failures that stand, and may be mistakes all the same (REVIEW R227): next to others, on a slow link, 10 s are too short for
     * some, whatever the pace; and an outage may end so shortly before a failure that the network seems to have worked. Answers that
     * took long show both, and so does silence all around. When nothing else runs, such a proxy is asked once more, by itself,
     * and its row changes only if it answers. Not one that has been dead for long, unless nobody else answered either.
     */
    private final Map<String, Retry> appeals = new LinkedHashMap<>();
    private int appealsInVain; // the last ones, in a row
    private long appealSince = NEVER;
    private long longAnswerAt = NEVER;
    /** The network the last look was on: -1 none, else ApplicationLoader.getAutodownloadNetworkType(). */
    private int lookedOn = -1;
    /** The checks that run: {started, the first answer of another proxy since then, 0: none}, both elapsed (R193), {others at its start}. */
    private final Map<String, long[]> runningSince = new HashMap<>();
    /** The proxies whose last check failed when an outage may have been to blame ({@link #mayHaveFailedInAnOutage}). */
    private final Set<String> maybeOutage = new HashSet<>();
    /** From when to when they were silent (elapsed). */
    private final Map<String, long[]> silentUntil = new HashMap<>();
    /** Those of them that were not alone: our own checks may be to blame as well, on a link too slow for so many (R227). */
    private final Set<String> silentTogether = new HashSet<>();
    /** REVIEW R200, Telegram's trouble with its proxy: since when it has had no connection that held (elapsed; 0: no trouble). */
    private long troubleSince;
    /**
     * The proxy in use has failed a check in the trouble: who is asked again now, to take its place. And until when it had
     * worked, as far as known (elapsed): what the others said before that is in doubt, also once the trouble is over.
     */
    private enum Doubt { NOBODYS, ON_SCREEN, ALL }
    private Doubt doubt = Doubt.NOBODYS;
    private long doubtedBefore;
    /**
     * The proxy Telegram tries (on a tap the screen draws its rows before proxySettingsChanged tells of the new one), and
     * since when, or, if it has answered a check meanwhile, when it last did.
     */
    private String tried;
    private long attemptSince;
    private boolean inUseAnswered;
    /** The proxy in use that was asked because of that, the last one. */
    private String askedInUse;
    /** Whether Telegram was connected through the proxy in use at the last change, and since when (elapsed). */
    private boolean up;
    private long upSince;
    /** The proxy screen in front of the user, if any: not one that another screen covers, or that was left with the app. */
    private Object screen;
    private final Runnable inUseLook = this::lookAtTheOneInUse;
    /** Round 13, "Check Now": who waits for a proxy's next final answer (its ping, or -1 for none). */
    private final Map<String, List<Utilities.Callback<Long>>> answerWaiters = new HashMap<>();
    private boolean startedPostScheduled;
    private final Runnable postStarted = () -> {
        startedPostScheduled = false;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChecksStarted);
    };
    /** Round 13: "Check Now" asked for these, and they have not answered yet. */
    private final Set<String> checkNowPending = new HashSet<>();
    /**
     * Round 13: the latest check of these is a "Check Now": the screens show its answer on the row, where the row is,
     * and do not re-sort for it (the owner checks a proxy, and it stays in front of them). A check of another kind
     * takes the proxy out when it starts.
     */
    private final Set<String> inPlace = new HashSet<>();
    /** How many checks of a proxy finished with an answer, and whether the last one was a success (in memory). */
    private final Map<String, Long> resultCounts = new HashMap<>();
    private final Map<String, Boolean> lastResults = new HashMap<>();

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

    /**
     * REVIEW R258 (the owner: "sometimes it suddenly goes and tests the proxies of all lists"; a user may not want that, or no test that
     * they did not ask for): which proxies are tested by themselves while a proxy screen is open. Whatever is chosen here, Test All and
     * Check Now test what the user asks for, the proxy in use is asked when Telegram does not get through it, and auto-switch, which has
     * a switch of its own, asks those it needs.
     */
    public static final int AUTO_TEST_OPEN_LIST = 0, AUTO_TEST_ALL_LISTS = 1, AUTO_TEST_OFF = 2;
    private int autoTest = MessagesController.getGlobalMainSettings().getInt("proxy_auto_test", AUTO_TEST_OPEN_LIST);
    /** The list in front of the user. */
    private String shownList;
    /** What Test All asked for and has no result yet: that is tested to its end, whichever list is open. */
    private final Set<String> askedByUser = new HashSet<>();
    private boolean userTested; // since the screen opened

    public int autoTest() {
        return autoTest;
    }

    public void setAutoTest(int mode) {
        autoTest = mode;
        MessagesController.getGlobalMainSettings().edit().putInt("proxy_auto_test", mode).apply();
        dropUnwanted();
    }

    /** Whether the app may test this one by itself, or does already: then a row that comes on screen only moves it forward. */
    private boolean mayTest(String id, boolean onScreen) {
        return autoTest == AUTO_TEST_ALL_LISTS || autoTest == AUTO_TEST_OPEN_LIST && (onScreen || queue.isInFront(id)) || isWaitedFor(id);
    }

    /** What has not started yet, and nobody wants any more: another list is open now, or the user has chosen otherwise. */
    private void dropUnwanted() {
        if (autoTest == AUTO_TEST_ALL_LISTS) {
            return;
        }
        final Set<String> kept = new HashSet<>(askedByUser);
        if (autoTest == AUTO_TEST_OPEN_LIST) {
            kept.addAll(queue.inFront());
        }
        final List<String> dropped = queue.cancelAllBut(CheckQueue.Priority.VISIBLE, kept);
        dropped.addAll(queue.cancelAllBut(CheckQueue.Priority.SWEEP, kept));
        if (dropped.isEmpty()) {
            return;
        }
        for (int i = 0; i < dropped.size(); i++) {
            sweptIds.remove(dropped.get(i)); // the user may come back to it at once
            othersAsked.remove(dropped.get(i));
        }
        forgetDropped();
        tellScreens();
    }

    /** Nobody has asked it yet: its row says so, and not that it is unavailable. */
    public boolean isUntested(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null || info.available || info.checking || resultCount(info) > 0) {
            return false;
        }
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
        return meta == null || meta.lastCheckAt == 0;
    }

    private ProxyCheckScheduler() {
        FileLog.d("proxy lists: up to " + queue.maxInFlight() + " checks at once, " + queue.urgentExtra() + " more for failover and Check Now");
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            NotificationCenter.getInstance(i).addObserver(this, NotificationCenter.didUpdateConnectionState);
        }
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyListsUpdated);
        up = connectionUp();
        newAttempt(true);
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

    private static boolean connectionUp() {
        final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
    }

    private static boolean connectingToProxy() {
        return ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState() == ConnectionsManager.ConnectionStateConnectingToProxy;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyListsUpdated) {
            onProxiesChanged();
        } else if (id == NotificationCenter.proxySettingsChanged) {
            onProxiesChanged(); // it may have been edited
            up = false; // the user or auto-switch has chosen a proxy: the connection there is, if any, is the last one's
            inUseSince = SystemClock.elapsedRealtime();
            newAttempt(!inTrouble());
        } else if (id == NotificationCenter.didUpdateConnectionState && account == UserConfig.selectedAccount) {
            onConnectionState();
            if (!retries.isEmpty() && connectionUp()) {
                dispatchRetries(); // Telegram connected: the network works, second tries may go
            }
            askOnceMore();
        }
    }

    /**
     * The lists have changed, or a proxy was edited (Telegram's form changes it in place). What is asked and waited for here is
     * about the proxies as they are now. One that the user has deleted is left alone (REVIEW R222): a check of it that waits is
     * not started, it has no second try, and it is not asked whether the network works. One that is back as a new object, with
     * a list's update, has the answer; one that is another proxy by now does not have the old one's (R223).
     */
    private void onProxiesChanged() {
        if (pending.isEmpty() && retries.isEmpty() && appeals.isEmpty() && lastAnswered == null && provenBy == null) {
            return;
        }
        final Map<String, List<SharedConfig.ProxyInfo>> there = new HashMap<>();
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            final SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            final String id = ProxyListsStore.identity(info.settings);
            List<SharedConfig.ProxyInfo> same = there.get(id);
            if (same == null) {
                there.put(id, same = new ArrayList<>(1));
            }
            same.add(info);
        }
        for (Iterator<Map.Entry<String, List<SharedConfig.ProxyInfo>>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, List<SharedConfig.ProxyInfo>> e = it.next();
            final String id = e.getKey();
            follow(id, e.getValue(), there.get(id), true);
            if (e.getValue().isEmpty()) {
                forget(id);
                if (!queue.isRunning(id)) { // else it ends by itself, for nobody
                    queue.drop(id);
                    it.remove();
                    tellScreens(); // it may have been the last one
                }
            }
        }
        for (Iterator<Map.Entry<String, Retry>> it = retries.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Retry> e = it.next();
            final Retry r = e.getValue();
            follow(e.getKey(), r.infos, there.get(e.getKey()), !r.shown);
            if (r.infos.isEmpty()) {
                forget(e.getKey());
                it.remove();
            }
        }
        for (Iterator<Map.Entry<String, Retry>> it = appeals.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Retry> e = it.next();
            follow(e.getKey(), e.getValue().infos, there.get(e.getKey()), isWaitedFor(e.getKey()));
            if (e.getValue().infos.isEmpty()) {
                it.remove();
            }
        }
        if (lastAnswered != null && !there.containsKey(ProxyListsStore.identity(lastAnswered))) {
            lastAnswered = null;
        }
        if (provenBy != null && !there.containsKey(ProxyListsStore.identity(provenBy))) {
            provenBy = null;
        }
    }

    /** The rows that wait for an answer about this identity: those that have it now, and no others. */
    private void follow(String id, List<SharedConfig.ProxyInfo> rows, List<SharedConfig.ProxyInfo> now, boolean checking) {
        for (SharedConfig.ProxyInfo info : rows) {
            if (now == null || !now.contains(info)) { // deleted, or another proxy by now, which may be asked for as well
                info.checking = !id.equals(ProxyListsStore.identity(info.settings)) && isPending(info);
            }
        }
        rows.clear();
        if (now != null) {
            rows.addAll(now);
            for (SharedConfig.ProxyInfo info : now) {
                info.checking = checking;
            }
        }
    }

    /**
     * The proxy is in no list any more, nor is anybody waiting for its answer. That it has failed, if it is not stored, is still
     * known after an Undo: its row shows that, and it is asked again.
     */
    private void forget(String id) {
        secondTries.remove(id);
        othersAsked.remove(id);
        oneMoreTry.remove(id);
        maybeOutage.remove(id);
        silentTogether.remove(id);
        answerWaiters.remove(id);
        checkNowPending.remove(id);
        askedAtLength.remove(id);
        firstAnswerWithin.remove(id);
    }

    private void onConnectionState() {
        final long now = SystemClock.elapsedRealtime();
        final boolean wasUp = up;
        up = connectionUp();
        if (up) {
            if (!wasUp) {
                upSince = now;
                AndroidUtilities.cancelRunOnUIThread(compareWithTheConnection);
                AndroidUtilities.runOnUIThread(compareWithTheConnection, ProxyRotationController.HELD_MS);
            }
        } else if (!connectingToProxy()) {
            troubleSince = 0; // no network, or no proxy: that says nothing about the proxy in use
        } else if (troubleSince == 0 || wasUp && now - upSince >= ProxyRotationController.HELD_MS) {
            newAttempt(true);
        }
    }

    /**
     * Telegram starts to try the proxy in use: it was chosen, its connection dropped, or the user is back in the app.
     * @param newTrouble false: another proxy was chosen in the middle of the trouble, which goes on until one works
     */
    private void newAttempt(boolean newTrouble) {
        tried = SharedConfig.currentProxy != null ? ProxyListsStore.identity(SharedConfig.currentProxy.settings) : null;
        attemptSince = SystemClock.elapsedRealtime();
        inUseAnswered = false;
        if (newTrouble) {
            troubleSince = connectingToProxy() ? attemptSince : 0;
            doubt = Doubt.NOBODYS;
        }
        lookAtTheOneInUse();
    }

    /** The user is back in the app: what was "connecting" in the background proves nothing. */
    public void onAppResumed() {
        newAttempt(true);
        ProxyHosts.getInstance().onAppResumed();
    }

    /** A proxy screen is in front of the user: it has opened, what covered it has closed, or the user is back in the app. */
    public void onScreenResumed(Object screen) {
        this.screen = screen;
        sweptIds.removeAll(unstoredFailures.keySet()); // auto-switch's, while nobody looked: the sweep that follows asks for them (R215)
        lookAtTheOneInUse();
        lookAtTheOthers();
        askOnceMore();
        provedInVain.clear();
        brokeOff = 0;
        proveTheFastest();
    }

    /** Nobody looks any more: what runs or is queued goes on, but nothing more is asked by itself (R192, R200). */
    public void onScreenPaused(Object screen) {
        if (this.screen == screen) { // else another one is in front already: that one is resumed first
            this.screen = null;
        }
    }

    private boolean inTrouble() {
        return troubleSince != 0 && !connectionHolds();
    }

    /**
     * Telegram is in trouble, and the proxy it tried has failed a check since: it needs another one, until it is connected
     * through one that has answered since.
     */
    private boolean inVain() {
        if (doubt == Doubt.NOBODYS || !inTrouble()) {
            return false;
        }
        final SharedConfig.ProxyInfo inUse = SharedConfig.currentProxy;
        return !connectionUp() || inUse == null || !inUse.available || isDoubted(inUse) || hasFailedOnce(inUse);
    }

    /** Telegram is connected, and has been for so long that it is not a dead proxy's few seconds (R112). */
    private boolean connectionHolds() {
        return connectionUp() && SystemClock.elapsedRealtime() - upSince >= ProxyRotationController.HELD_MS;
    }

    /**
     * REVIEW R200: while the user looks at a proxy screen, the proxy in use is asked again once Telegram has tried it for
     * 10 s, whatever the connection's state is by then. Results are reused for 15 minutes, and for as long the screen went
     * on about a proxy that had just been blocked: "Connecting to the fastest", with a hundred others in the list.
     * If it answers, that holds for the 10 s to connect and the 30 s after which a connection holds: it may be blocked
     * right after, and where no connection holds, on a weak network, nothing else would show it.
     */
    private void lookAtTheOneInUse() {
        AndroidUtilities.cancelRunOnUIThread(inUseLook);
        if (screen == null || !inTrouble()) {
            return;
        }
        final long left = attemptSince + patience() - SystemClock.elapsedRealtime();
        if (left > 0) {
            AndroidUtilities.runOnUIThread(inUseLook, left);
        } else if (SharedConfig.isProxyEnabled()) {
            askedInUse = ProxyListsStore.identity(SharedConfig.currentProxy.settings);
            askedAtLength.add(askedInUse); // no connection holds: does one through this proxy last at all? (R250)
            request(SharedConfig.currentProxy, CheckQueue.Priority.USER, false); // the whole screen goes by it, on every tab
        }
    }

    /** So long after {@link #attemptSince} the proxy in use is asked, if Telegram still has no connection that holds. */
    private long patience() {
        return !inUseAnswered ? IN_VAIN_MS : breaksOff(SharedConfig.currentProxy) ? KNOWN_TO_BREAK_MS : IN_VAIN_MS + ProxyRotationController.HELD_MS;
    }

    /** Nobody on screen answers either (REVIEW R200): some of the proxies that are not on screen may still work. */
    private void lookAtTheOthers() {
        if (screen == null || doubt != Doubt.ON_SCREEN || !inTrouble() || !nothingAnswers()) {
            return;
        }
        doubt = Doubt.ALL;
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            ask(SharedConfig.proxyList.get(i), CheckQueue.Priority.SWEEP, false);
        }
        pump();
    }

    /**
     * Whether a proxy is asked again though its result is young, because that is from before Telegram's trouble with the
     * proxy in use (REVIEW R200). That one is, after 10 s. When it has failed, those that come on screen are, the fastest
     * ones, until one of them has taken its place; when nobody answers, all are. One step after the other: on a slow link
     * the checks would take the room that a working proxy needs to reconnect (R190).
     */
    private boolean isOutOfDate(SharedConfig.ProxyInfo info, CheckQueue.Priority priority) {
        if (!inTrouble()) {
            return false;
        }
        if (info == SharedConfig.currentProxy) {
            return info.availableCheckTime <= attemptSince && SystemClock.elapsedRealtime() - attemptSince >= patience()
                    && ProxyListsStore.identity(info.settings).equals(tried);
        }
        return isDoubted(info) && inVain() && (doubt == Doubt.ALL || priority == CheckQueue.Priority.VISIBLE);
    }

    /** The rows on screen, when checks have started or failed (proxyChecksStarted): some may be out of date now (R200). */
    public void lookAgain(List<SharedConfig.ProxyInfo> onScreen) {
        if (screen == null || !inVain()) {
            return; // results are reused; a row asks when it comes on screen
        }
        for (int i = 0; i < onScreen.size(); i++) {
            ask(onScreen.get(i), CheckQueue.Priority.VISIBLE, false);
        }
        pump();
    }

    /**
     * "Connect to the fastest" (PLAN §3.2): of the proxies that work, the one with the lowest ping, or null. Its last
     * answer has to stand, though (REVIEW R200). One that is being asked again counts only while there is no other: a dead
     * one takes 10 s to fail, and the row went on offering it, or saying that it connects to it, while others had just
     * answered. (Not so the one in use, if it has answered since: its later checks would make the row change to and fro.)
     * Once it has failed it does not count at all. And once the proxy in use has failed, those that have answered since come
     * before those that have not been asked, and so does one that Telegram is connected through.
     */
    public SharedConfig.ProxyInfo fastestOf(List<SharedConfig.ProxyInfo> proxies) {
        SharedConfig.ProxyInfo best = null, connected = null;
        int bestDoubt = 0;
        for (int i = 0; i < proxies.size(); i++) {
            final SharedConfig.ProxyInfo info = proxies.get(i);
            if (!info.available || info.ping <= 0) {
                continue;
            }
            final boolean inUse = info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled();
            final int standing = standing(info);
            if (inUse && standing <= 0 && connectionUp() && (connectionHolds() || !hasFailedOnce(info))) {
                connected = info; // it works, whatever becomes of its check
                continue;
            }
            final int itsDoubt = standing > 0 ? 3 : info.checking && !(inUse && inUseAnswered) ? 2 : !inUse && isDoubted(info) ? 1 : inUse ? bestStanding() : standing; // the one in use has its 10 s
            if ((best == null || itsDoubt < bestDoubt || itsDoubt == bestDoubt && info.ping < best.ping) && !hasFailedOnce(info)) {
                best = info;
                bestDoubt = itsDoubt;
            }
        }
        return connected != null && (best == null || isDoubted(best) || connected.ping <= best.ping) ? connected : best;
    }

    /**
     * Proxies that answer every check, and through which Telegram's connection keeps dropping (REVIEW R239): a check is one short
     * exchange. One in six of the public proxies that worked dropped three times or more within 20 s. Since when (elapsed), on this
     * kind of network.
     */
    private final Map<String, Long> dropping = new HashMap<>();
    /** What the long checks have shown on this kind of network (REVIEW R250), and when: the connection breaks off, or it lasts. */
    private final Map<String, Long> breaking = new HashMap<>(), lasting = new HashMap<>();
    /** Those that answered, and fell silent before the check was through: when, and how long the first answer took (REVIEW R263). */
    private final Map<String, long[]> brief = new HashMap<>();
    /** What has been answered over Telegram's own connection: when, and how long it took (REVIEW R264). */
    private final Map<String, long[]> answeredOver = new HashMap<>();
    private long inUseSince = NEVER; // the proxy, as far as is known
    private final Runnable compareWithTheConnection = this::compareWithTheConnection;
    /** When a long check has ended without that, after how many answers (not all its questions may have had their turn), and how often in a row. */
    private final Map<String, long[]> unbroken = new HashMap<>();
    /** The most answers that a connection has given here before it broke off. */
    private int mostBeforeBreaking;
    private int droppingOn = -1;
    /** The last time a long check's connection broke off, and whether as many do as last: else it was that proxy's own doing. */
    private long brokeOffAt = NEVER;
    private boolean theyBreakOffHere;
    private static final long DROPPING_MS = 30 * 60_000L;
    /** The checks that run and ask until the connection would show that it does not last, and those that shall when they start. */
    private final Set<String> longChecks = new HashSet<>(), askedAtLength = new HashSet<>();
    private final Map<String, Integer> firstAnswerWithin = new HashMap<>();
    /** While its connection is known to break off, the proxy in use is asked this seldom whether it works at all. */
    private static final long KNOWN_TO_BREAK_MS = 5 * 60_000L;

    /** For half an hour the others come first, whatever this one's ping. */
    public void noteDropping(SharedConfig.ProxyInfo info) {
        if (info == null) {
            return; // the state may still be reported when the proxy has just been deleted
        }
        forgetWhatWasOnAnother();
        final String id = ProxyListsStore.identity(info.settings);
        if (dropping.put(id, SystemClock.elapsedRealtime()) == null) {
            FileLog.d("proxy lists: the connection through " + tag(id) + " keeps dropping: the others come first");
        }
    }

    private void forgetWhatWasOnAnother() {
        final int network = ApplicationLoader.getAutodownloadNetworkType();
        if (network != droppingOn) {
            droppingOn = network;
            dropping.clear();
            breaking.clear();
            lasting.clear();
            unbroken.clear();
            mostBeforeBreaking = 0;
            theyBreakOffHere = false;
            brokeOffAt = NEVER;
        }
    }

    /** A long check has ended with an answer: the latest one counts. */
    private void noteLongCheck(String id, long answer) {
        forgetWhatWasOnAnother();
        final long now = SystemClock.elapsedRealtime();
        final boolean lasts = CheckAnswer.lasts(answer);
        final int answers = CheckAnswer.answered(answer);
        if (CheckAnswer.passed(answer)) {
            final long[] before = unbroken.get(id);
            unbroken.put(id, new long[]{now, answers == 0 ? CheckAnswer.HOLD_QUESTIONS : answers, 1 + (before != null && now - before[0] < DROPPING_MS ? before[2] : 0)});
            if (!lasts) {
                return; // the link is too slow for so many questions, or it is a WEB proxy: nobody knows
            }
        }
        (lasts ? lasting : breaking).put(id, now);
        (lasts ? breaking : lasting).remove(id);
        if (!lasts) {
            unbroken.remove(id);
            mostBeforeBreaking = Math.max(mostBeforeBreaking, answers);
            brokeOffAt = now;
            FileLog.d("proxy lists: the connection through " + tag(id) + " breaks off after " + answers + " answers");
        }
        theyBreakOffHere = known(breaking, now) >= known(lasting, now);
    }

    private static int known(Map<String, Long> when, long now) {
        int n = 0;
        for (long at : when.values()) {
            if (now - at < DROPPING_MS) {
                n++;
            }
        }
        return n;
    }

    /** The user has chosen it all the same. */
    public void forgetDropping(SharedConfig.ProxyInfo info) {
        if (info != null) {
            final String id = ProxyListsStore.identity(info.settings);
            dropping.remove(id);
            breaking.remove(id);
        }
    }

    /** It answers, but its connection does not last: Telegram's own kept dropping lately, or a long check's broke off. */
    public boolean isDropping(SharedConfig.ProxyInfo info) {
        return isKnown(dropping, info, DROPPING_MS) || isKnown(breaking, info, DROPPING_MS);
    }

    /**
     * Where that puts it among those that answer: 1 after the others; -1 before them, if its connection is known to last while others'
     * break off on this network. Where hardly anybody's does, the ping alone counts: one public proxy in fifty hangs up by itself, and
     * with that the sixteenth in speed was "the fastest" (REVIEW R255).
     */
    public int standing(SharedConfig.ProxyInfo info) {
        return isDropping(info) ? 1 : lasts(info) ? bestStanding() : 0;
    }

    private int bestStanding() {
        return theyBreakOffHere && SystemClock.elapsedRealtime() - brokeOffAt < DROPPING_MS ? -1 : 0;
    }

    /** Its connection does not last, says a long check (REVIEW R250): not what became of Telegram's own. */
    public boolean breaksOff(SharedConfig.ProxyInfo info) {
        return isKnown(breaking, info, DROPPING_MS);
    }

    /** A long check has shown lately that its connection lasts. */
    public boolean lasts(SharedConfig.ProxyInfo info) {
        return lasts(info, DROPPING_MS);
    }

    /** The same, no longer ago than this. */
    public boolean lasts(SharedConfig.ProxyInfo info, long maxAgeMs) {
        return isKnown(lasting, info, maxAgeMs) && !isKnown(dropping, info, DROPPING_MS);
    }

    /**
     * Its connection has not broken off in its last long check, no longer ago than this, whatever became of Telegram's own. One late answer ends the questions,
     * for the link's sake. After no more of them than others answered before they broke off here, that says nothing yet: with five of 64 one that breaks off was
     * taken for better than the proxy in use, which did so as well (REVIEW R250). So it is asked once more. If the link has no time for more answers then either,
     * nobody will know, and it may be the better one.
     */
    public boolean passedLongCheck(SharedConfig.ProxyInfo info, long maxAgeMs) {
        final long[] held = droppingOn != ApplicationLoader.getAutodownloadNetworkType() ? null : unbroken.get(ProxyListsStore.identity(info.settings));
        return held != null && SystemClock.elapsedRealtime() - held[0] < maxAgeMs && (!theyBreakOffHere || held[1] > mostBeforeBreaking || held[2] >= 2);
    }

    /** It gave no answer the last time it was asked, whoever asked, no longer ago than this. */
    public boolean failedLately(SharedConfig.ProxyInfo info, long maxAgeMs) {
        final String id = ProxyListsStore.identity(info.settings);
        final long[] unstored = unstoredFailures.get(id);
        if (unstored != null) { // the first is no verdict if the network may have been away
            return SystemClock.elapsedRealtime() - unstored[1] < (unstored[2] == 1 && maybeOutage.contains(id) ? Math.min(maxAgeMs, CheckQueue.FRESH_MS) : maxAgeMs);
        }
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        return ProxyHealth.lastCheckFailed(meta) && CheckQueue.isFresh(System.currentTimeMillis(), meta.lastCheckAt, maxAgeMs);
    }

    /** On a proxy screen, so many proxies whose connection is known to last are enough to choose from. */
    private static final int ENOUGH_LASTING = 3;
    /** The most long checks at once that nobody has asked for. */
    private static final int PROVE_AT_ONCE = 6;
    /** Those that run (since when, elapsed), those that gave no answer since the screen was opened, and how many broke off. */
    private final Map<String, Long> proving = new HashMap<>();
    private final Set<String> provedInVain = new HashSet<>();
    private int brokeOff;

    /**
     * REVIEW R250: while a proxy screen is open, the fastest proxies get a long check, by themselves and without a word on their
     * rows, until a few are known whose connection lasts: first in the list in front of the user, then in all of them. The rows
     * of the others that broke off say so, and "Connect to the fastest" leaves them out. Where nothing cuts connections, that is
     * three checks of 10 KB in half an hour. In Iran it took fourteen, on average, until one lasted.
     */
    private void proveTheFastest() {
        final long now = SystemClock.elapsedRealtime();
        final boolean busy = queue.runningCount() > 0 || queue.queuedCount() > 0;
        if (screen == null || busy && pace != null && pace.limit() < CheckQueue.MAX_IN_FLIGHT_ENGINE || autoTest == AUTO_TEST_OFF && !userTested) {
            return; // on a slow link the checks that show whether a proxy answers at all come first
        }
        for (int pass = 0; pass < (autoTest == AUTO_TEST_ALL_LISTS ? 2 : 1); pass++) {
            final List<SharedConfig.ProxyInfo> some = new ArrayList<>();
            int missing = ENOUGH_LASTING;
            for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
                final SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
                if (!info.available || info.ping <= 0 || info.settings.getType() == ProxySettings.Type.WEB || isDropping(info)
                        || pass == 0 && !queue.isInFront(ProxyListsStore.identity(info.settings))) {
                    continue;
                }
                if (lasts(info)) {
                    missing--;
                } else if (!info.checking && !provedInVain.contains(ProxyListsStore.identity(info.settings))) {
                    some.add(info);
                }
            }
            if (missing <= 0 || some.isEmpty()) {
                continue;
            }
            Collections.sort(some, (a, b) -> Long.compare(a.ping, b.ping));
            // As many as are missing, and more where most of them break off. tgnet without the engine has four connections for all checks.
            final int atOnce = pace == null ? busy ? 1 : ENOUGH_LASTING : Math.min(PROVE_AT_ONCE, missing + brokeOff);
            for (int i = 0; i < some.size() && i < atOnce; i++) {
                final Long since = proving.get(ProxyListsStore.identity(some.get(i).settings));
                if (since == null || now - since > WATCHDOG_MS) {
                    prove(some.get(i), now);
                }
            }
            return;
        }
    }

    private void prove(SharedConfig.ProxyInfo info, long now) {
        final String id = ProxyListsStore.identity(info.settings);
        proving.put(id, now);
        ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(info.settings, CheckAnswer.HOLD_QUESTIONS, 0, answer -> AndroidUtilities.runOnUIThread(() -> {
            proving.remove(id);
            if (answer == -1 || CheckAnswer.passed(answer) && !CheckAnswer.lasts(answer)) {
                provedInVain.add(id); // its row says what its own check said; or the link is too slow for a proof
            } else {
                noteLongCheck(id, answer);
                if (isDropping(info)) {
                    brokeOff++;
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
            }
            proveTheFastest();
        }));
    }

    private boolean isKnown(Map<String, Long> kind, SharedConfig.ProxyInfo info, long maxAgeMs) {
        if (kind.isEmpty() || info == null || droppingOn != ApplicationLoader.getAutodownloadNetworkType()) {
            return false;
        }
        final Long since = kind.get(ProxyListsStore.identity(info.settings));
        return since != null && SystemClock.elapsedRealtime() - since < maxAgeMs;
    }

    /** It answered before the proxy in use failed, not since: that one had answered then, too (REVIEW R200). */
    private boolean isDoubted(SharedConfig.ProxyInfo info) {
        return info.availableCheckTime < doubtedBefore;
    }

    /** Whether the proxy failed its last check, and waits for its second try or has it now: its row says Checking. */
    private boolean hasFailedOnce(SharedConfig.ProxyInfo info) {
        if (!info.checking) {
            return false;
        }
        final String id = ProxyListsStore.identity(info.settings);
        return retries.containsKey(id) || secondTries.contains(id);
    }

    /**
     * Asks for a check of one proxy.
     * @param force the user asked (Update): a young result is not reused
     * @return true if it is queued, running or waiting for its second try; false if a result young enough for who
     * asks is reused, or the user does not want it tested by itself (R258)
     */
    public boolean request(SharedConfig.ProxyInfo info, CheckQueue.Priority priority, boolean force) {
        final boolean asked = ask(info, priority, force);
        if (priority == CheckQueue.Priority.VISIBLE) {
            pumpSoon();
        } else {
            pump();
        }
        return asked;
    }

    /** For auto-switch, now, and its first answer may take no longer than this. */
    public void requestWithin(SharedConfig.ProxyInfo info, int withinMs) {
        firstAnswerWithin.put(ProxyListsStore.identity(info.settings), withinMs);
        request(info, CheckQueue.Priority.FAILOVER, true);
    }

    /** {@link #request} without starting anything: who asks for many calls {@link #pump} once they are all queued. */
    private boolean ask(SharedConfig.ProxyInfo info, CheckQueue.Priority priority, boolean force) {
        if (info == null || info.settings == null) {
            return false;
        }
        final String id = ProxyListsStore.identity(info.settings);
        final boolean onScreen = priority == CheckQueue.Priority.VISIBLE;
        if (!force && (onScreen || priority == CheckQueue.Priority.SWEEP) && !mayTest(id, onScreen)) {
            return false;
        }
        final Retry waiting = retries.get(id);
        if (waiting != null) {
            if (priority != CheckQueue.Priority.FAILOVER && !(force && waiting.shown)) {
                addInfo(waiting.infos, info); // its second try is waiting for the network
                if (priority.ordinal() < waiting.priority.ordinal()) {
                    waiting.priority = priority;
                }
                if (waiting.shown) {
                    return false; // and its failure shows meanwhile
                }
                markChecking(info); // it stays "Checking"
                return true;
            }
            retries.remove(id);
            for (SharedConfig.ProxyInfo w : waiting.infos) {
                addInfo(pendingInfos(id), w);
            }
            if (priority == CheckQueue.Priority.FAILOVER) {
                secondTries.add(id); // failover needs it now: the second try goes at once, with failover's priority
                othersAsked.put(id, waiting.priority); // and if it fails, the others' is still to come (R212)
            } // else the user asks again after its failure was shown: from the start
        }
        final long now = System.currentTimeMillis();
        final boolean failover = priority == CheckQueue.Priority.FAILOVER;
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        long lastCheckAt = meta != null ? meta.lastCheckAt : 0;
        final long[] unstored = unstoredFailures.get(id);
        if (unstored != null && unstored[0] >= lastCheckAt) {
            // Its latest result is a failure that is not stored: reused while young (2 minutes for failover, a minute for
            // the screens), then checked again; the stored result before it says nothing about now. Failover does not
            // reuse one that an outage may be to blame for (R194: after the outage every proxy looked dead).
            final long age = SystemClock.elapsedRealtime() - unstored[1];
            final boolean young = age >= 0 && (failover ? age < CheckQueue.FRESH_MS && !maybeOutage.contains(id) : age < UNSTORED_REUSE_MS);
            if (young && !failover && !force && !queue.isRunning(id) && !queue.isQueued(id)) {
                // The screen shows it, and like any first failure it gets its second try once the network works (R192:
                // the row said Unavailable for as long as nothing made the screen ask again).
                final Retry r = new Retry(unstored[1], priority, new ArrayList<>(Collections.singletonList(info)));
                r.shown = true;
                retries.put(id, r);
                scheduleRetryPoll(Math.max(0, RETRY_DELAY_MS - age));
                return false;
            }
            lastCheckAt = young ? now : 0;
        }
        final boolean again = force || waiting != null || isOutOfDate(info, priority);
        final long maxAge = again ? 0 : failover ? CheckQueue.FRESH_MS : CheckQueue.STALE_MS;
        final boolean queued = enqueue(id, info.settings, priority, now, lastCheckAt, maxAge);
        if (queued) {
            if (priority == CheckQueue.Priority.VISIBLE) {
                queue.shown(id, SystemClock.elapsedRealtime());
            }
            addInfo(pendingInfos(id), info);
            // Shown as "Checking" from the moment it is queued, as the previous code did for every proxy it asked
            // the native client to check (which queues beyond 4 itself).
            markChecking(info);
        }
        return queued;
    }

    /** Tells the queue what the check costs: WEB ones run one at a time, a fake-TLS one weighs two on a slow link (R189). */
    private boolean enqueue(String id, ProxySettings settings, CheckQueue.Priority priority, long now, long lastCheckAt, long maxAge) {
        final ProxySettings.Type type = settings.getType();
        final boolean fakeTls = type == ProxySettings.Type.MTPROTO && ProxyLink.isFakeTls(settings.getSecret());
        if (!secondTries.contains(id)) {
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
            final boolean dead = ProxyHealth.lastCheckFailed(meta);
            queue.known(id, meta != null && meta.lastCheckAt > 0 && !dead, dead);
        }
        final boolean queued = queue.request(id, type == ProxySettings.Type.WEB, fakeTls, priority, now, lastCheckAt, maxAge);
        if (queued && priority != CheckQueue.Priority.FAILOVER) {
            final CheckQueue.Priority before = othersAsked.get(id);
            if (before == null || priority.ordinal() < before.ordinal()) {
                othersAsked.put(id, priority);
            }
        }
        return queued;
    }

    /**
     * Round 14 (the owner: "Test All or Check Now, and the row keeps its old ping, never says Checking"): the rows on
     * screen were drawn again only when an answer came. A proxy that starts being checked now tells the screens, once
     * for all that start together (Test All starts a list's worth at once).
     */
    private void markChecking(SharedConfig.ProxyInfo info) {
        if (info.checking) {
            return;
        }
        info.checking = true;
        tellScreens();
    }

    private void tellScreens() {
        if (!startedPostScheduled) {
            startedPostScheduled = true;
            AndroidUtilities.runOnUIThread(postStarted, 50);
        }
    }

    private static boolean isInUse(String id) {
        return SharedConfig.isProxyEnabled() && id.equals(ProxyListsStore.identity(SharedConfig.currentProxy.settings));
    }

    private List<SharedConfig.ProxyInfo> pendingInfos(String id) {
        List<SharedConfig.ProxyInfo> infos = pending.get(id);
        if (infos == null) {
            pending.put(id, infos = new ArrayList<>(1));
        }
        return infos;
    }

    private static void addInfo(List<SharedConfig.ProxyInfo> infos, SharedConfig.ProxyInfo info) {
        if (!infos.contains(info)) {
            infos.add(info);
        }
    }

    /**
     * The proxy screen: every proxy whose last result is older than 15 minutes (or that has none), behind the visible
     * rows. Proxies checked less than 15 minutes ago keep their result, also after a restart (round 12).
     * The screen asks on every change of its rows; within SWEEP_DEBOUNCE_MS of a sweep only proxies that sweep did not
     * ask for yet are asked for (REVIEW R181: a list added right after the screen opened, whose sweep had nothing to
     * check, was left unchecked but for its rows on screen, until the rows changed again, minutes later or never).
     */
    public void requestSweep(List<SharedConfig.ProxyInfo> proxies) {
        final long now = SystemClock.elapsedRealtime();
        final boolean sameWindow = lastSweepAt > 0 && now >= lastSweepAt && now - lastSweepAt < SWEEP_DEBOUNCE_MS;
        if (!sameWindow) {
            lastSweepAt = now;
            sweptIds.clear();
        }
        final boolean newFirst = nothingAnswers();
        for (SharedConfig.ProxyInfo info : likelyFirst(proxies)) {
            final String id = ProxyListsStore.identity(info.settings);
            if (!mayTest(id, false) || !sweptIds.add(id)) {
                continue; // not by itself (R258: by the user's choice, or not yet: its list is not open), or asked for by this window's sweep already
            }
            // A list has been updated where nothing answers (R195): what is new in it does not wait for a hundred dead ones.
            final ListsState.ProxyMeta meta = newFirst ? ProxyListsStore.meta(id, false) : null;
            final boolean isNew = newFirst && (meta == null || meta.lastCheckAt == 0);
            ask(info, isNew ? CheckQueue.Priority.VISIBLE : CheckQueue.Priority.SWEEP, false);
        }
        pumpSoon(); // once all are queued: one by one, the free places went to whatever comes first in the list (R198)
    }

    /**
     * The proxy screen shows this list, one of its tabs: of what the screens ask for, its proxies go first (REVIEW R203), and unless the
     * user wants all lists tested, they are the only ones (R258). A sweep is to follow.
     */
    public void onListShown(String listId) {
        shownList = listId;
        queue.setInFront(ProxyListsStore.membersOf(listId));
        dropUnwanted();
    }

    /**
     * A whole batch has failed in a row, or all there are, and the screens show no other proxy that works; the one in use
     * does not, or Telegram would be connected. Once the one in use has failed a check, "connected" says no more (R112),
     * and neither do results from before that trouble (R200).
     */
    private boolean nothingAnswers() {
        final boolean inVain = inVain();
        if (failedInARow == 0 || connectionUp() && !inVain) {
            return false;
        }
        if (failedInARow < Limits.FAILOVER_TOP_N && !(inVain && doubt == Doubt.ALL)) { // all those on screen had failed then
            int left = queue.runningCount() + queue.queuedCount();
            if (inVain && SharedConfig.isProxyEnabled()) {
                final String inUse = ProxyListsStore.identity(SharedConfig.currentProxy.settings);
                if (queue.isRunning(inUse) || queue.isQueued(inUse)) {
                    left--; // its second try, as Telegram is "connected" through it for a moment: no sign of the others
                }
            }
            if (left > 0) {
                return false;
            }
        }
        for (SharedConfig.ProxyInfo info : SharedConfig.proxyList) {
            if (info.available && info != SharedConfig.currentProxy && !isPending(info) && !(inVain && isDoubted(info))
                    && (autoTest == AUTO_TEST_ALL_LISTS || queue.isInFront(ProxyListsStore.identity(info.settings)))) { // nobody asks the others now
                return false;
            }
        }
        return true;
    }

    /**
     * "Test All" on a list's card (round 13): its proxies are checked again now, whatever the age of their results, and
     * first those the user sees (REVIEW R204: they had their turn in the list's order, up to two minutes later).
     */
    public void recheck(List<SharedConfig.ProxyInfo> proxies, List<SharedConfig.ProxyInfo> onScreen) {
        for (int i = 0; i < onScreen.size(); i++) {
            ask(onScreen.get(i), CheckQueue.Priority.VISIBLE, true);
        }
        for (SharedConfig.ProxyInfo info : likelyFirst(proxies)) {
            ask(info, CheckQueue.Priority.SWEEP, true);
            askedByUser.add(ProxyListsStore.identity(info.settings));
        }
        userTested = true;
        pump();
    }

    /** After "Update": the list's new proxies, and those whose result is older than 15 minutes. */
    public void checkStale(List<SharedConfig.ProxyInfo> proxies) {
        for (SharedConfig.ProxyInfo info : likelyFirst(proxies)) {
            ask(info, CheckQueue.Priority.SWEEP, false);
        }
        pumpSoon(); // the list's rows are drawn again a moment later (R206)
    }

    /**
     * The order in which many are asked (REVIEW R205): those that answered last time first; the queue puts those that failed
     * last. A dead one takes the engine's whole 10 s: where six of ten were dead, asked in the list's order the last that
     * works had its new result after 73 s, and only then was "the fastest" the fastest.
     */
    private static List<SharedConfig.ProxyInfo> likelyFirst(List<SharedConfig.ProxyInfo> proxies) {
        final List<SharedConfig.ProxyInfo> answered = new ArrayList<>(proxies.size()), others = new ArrayList<>();
        for (int i = 0; i < proxies.size(); i++) {
            final SharedConfig.ProxyInfo info = proxies.get(i);
            if (info != null && info.settings != null) {
                (info.available ? answered : others).add(info);
            }
        }
        answered.addAll(others);
        return answered;
    }

    /**
     * "Check Now" in a proxy's menu (round 13): checked again at once, ahead of a sweep, and with the engine even while
     * background checks hold every slot (round 15: CheckQueue.Priority.USER); onAnswer gets its final answer
     * (the ping, or -1 when it failed or gave none), after a second try if it needs one.
     */
    public void checkNow(SharedConfig.ProxyInfo info, Utilities.Callback<Long> onAnswer) {
        if (info == null || info.settings == null) {
            return;
        }
        final String id = ProxyListsStore.identity(info.settings);
        if (onAnswer != null) {
            List<Utilities.Callback<Long>> waiters = answerWaiters.get(id);
            if (waiters == null) {
                answerWaiters.put(id, waiters = new ArrayList<>(1));
            }
            waiters.add(onAnswer);
        }
        checkNowPending.add(id);
        inPlace.add(id);
        if (!request(info, CheckQueue.Priority.USER, true)) {
            answered(id, -1); // it could not be checked
        }
    }

    /** Whether the proxy's latest check is a "Check Now": its answer updates the row in place, the order stays. */
    public boolean keepsOrder(SharedConfig.ProxyInfo info) {
        return info != null && info.settings != null && inPlace.contains(ProxyListsStore.identity(info.settings));
    }

    private void answered(String id, long time) {
        checkNowPending.remove(id);
        tell(answerWaiters.remove(id), time);
    }

    private static void tell(List<Utilities.Callback<Long>> waiters, long time) {
        if (waiters != null) {
            for (Utilities.Callback<Long> w : waiters) {
                try {
                    w.run(time);
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
    }

    /** A proxy screen closed: what it asked for and has not started yet is dropped (running checks finish). */
    public void onScreenClosed() {
        if (screen != null) {
            return; // it was opened over another one, by a link: that one is in front of the user again, with its own checks
        }
        lastSweepAt = 0; // the next visit looks at every proxy's age again
        sweptIds.clear();
        askedByUser.clear();
        userTested = false;
        queue.setInFront(Collections.emptySet());
        shownList = null;
        queue.cancel(CheckQueue.Priority.USER);
        queue.cancel(CheckQueue.Priority.VISIBLE);
        queue.cancel(CheckQueue.Priority.SWEEP);
        forgetDropped();
        othersAsked.clear();
        // Second tries that never got their chance: nothing is stored, the rows show what they showed before.
        answerWaiters.keySet().removeAll(retries.keySet());
        checkNowPending.removeAll(retries.keySet());
        for (Map.Entry<String, Retry> e : retries.entrySet()) {
            final Retry r = e.getValue();
            if (r.connected && connectionUp()) {
                stands(e.getKey(), r.infos, r.failedAt); // nobody will ask again: as far as anybody knows, it is dead
            }
            for (SharedConfig.ProxyInfo info : r.infos) {
                info.checking = false;
            }
        }
        retries.clear();
        oneMoreTry.clear();
        AndroidUtilities.cancelRunOnUIThread(retryPoll);
        retryPollAt = 0;
    }

    /** What was dropped from the queue before it started: nothing is stored, its rows show what they showed before. */
    private void forgetDropped() {
        for (Iterator<Map.Entry<String, List<SharedConfig.ProxyInfo>>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, List<SharedConfig.ProxyInfo>> e = it.next();
            if (!queue.isQueued(e.getKey()) && !queue.isRunning(e.getKey())) {
                for (SharedConfig.ProxyInfo info : e.getValue()) {
                    info.checking = false;
                }
                secondTries.remove(e.getKey());
                oneMoreTry.remove(e.getKey()); // it has not had that one
                answerWaiters.remove(e.getKey()); // the screen that waited for it is gone
                checkNowPending.remove(e.getKey());
                it.remove();
            }
        }
    }

    /**
     * Auto-switch has its answer (REVIEW R213): what it asked for and has not started is dropped, or left to the others who
     * have asked for it. Where most proxies are dead it asks for all of them in the end; one answered, and the other 87 were
     * checked all the same, twelve at once, for more than a minute, before anything the user asked for.
     * @param but the proxy whose own check still decides, or null
     */
    public void failoverNeedsNoMore(SharedConfig.ProxyInfo but) {
        final Map<String, CheckQueue.Priority> others = new HashMap<>(othersAsked);
        if (but != null) {
            others.put(ProxyListsStore.identity(but.settings), CheckQueue.Priority.FAILOVER);
        }
        // Of those left, a second try that auto-switch took while it waited for the network is a first one again: there may
        // still be none, and then its failure is no verdict.
        secondTries.removeAll(queue.release(CheckQueue.Priority.FAILOVER, others));
        forgetDropped();
        tellScreens();
    }

    /**
     * True while one of these proxies is queued or being checked: a tab puts its rows in order once none is (R21), whatever
     * goes on in the other lists (REVIEW R203: a hundred dead proxies there kept it waiting for minutes).
     */
    public boolean isChecking(List<SharedConfig.ProxyInfo> infos) {
        if (isIdle()) {
            return false;
        }
        for (int i = 0; i < infos.size(); i++) {
            if (isPending(infos.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** True when no check is queued or running, and no row says "Checking". */
    public boolean isIdle() {
        if (queue.queuedCount() != 0 || queue.runningCount() != 0) {
            return false;
        }
        for (Retry r : retries.values()) {
            if (!r.shown) {
                return false;
            }
        }
        return true;
    }

    /** True while the proxy is queued, being checked, or waiting for its second try with its failure not shown yet. */
    public boolean isPending(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return false;
        }
        return isWaitedFor(ProxyListsStore.identity(info.settings));
    }

    private boolean isWaitedFor(String id) {
        final Retry waiting = retries.get(id);
        return queue.isQueued(id) || queue.isRunning(id) || waiting != null && !waiting.shown;
    }

    /**
     * The latency of the proxy's latest check, if it answered and that was less than maxAgeMs ago; -1 otherwise
     * (no answer, too old, or a later failure that is not stored, such as auto-switch's).
     */
    public long latestLatency(SharedConfig.ProxyInfo info, long maxAgeMs) {
        if (info == null || info.settings == null) {
            return -1;
        }
        final String id = ProxyListsStore.identity(info.settings);
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        if (meta == null || !CheckQueue.isFresh(System.currentTimeMillis(), meta.lastCheckAt, maxAgeMs)
                || meta.lastOkAt != meta.lastCheckAt || meta.lastGoodLatencyMs <= 0) {
            return -1;
        }
        final long[] unstored = unstoredFailures.get(id);
        return unstored != null && unstored[0] >= meta.lastCheckAt ? -1 : meta.lastGoodLatencyMs;
    }

    /**
     * How many checks of the proxy have finished with an answer (success or failure, stored or not) since the app
     * started. A caller notes it, asks for a check, and knows the answer came when it grows.
     */
    public long resultCount(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return 0;
        }
        final Long n = resultCounts.get(ProxyListsStore.identity(info.settings));
        return n == null ? 0 : n;
    }

    /**
     * Whether the proxy's last check failed, and an outage may be to blame (REVIEW R193): it timed out, and no other proxy
     * had answered while it ran, or only within the last 3 s of it. The network may have come back just after the engine's
     * last try: auto-switch left a working proxy 1.4 s after Telegram had reconnected through it (emulator run
     * 50854938123: 20 s of network, 10 s without). When only the proxy is cut, the others answer long before: 6.8 s and
     * more in runs 50925536354 and 50843164384.
     */
    public boolean mayHaveFailedInAnOutage(SharedConfig.ProxyInfo info) {
        return info != null && info.settings != null && maybeOutage.contains(ProxyListsStore.identity(info.settings));
    }

    /**
     * A long check has its first answer seconds before it ends (REVIEW R250). So another proxy's failure that looked like an outage's, as
     * nobody had answered while it was silent, may turn out to be its own: somebody had, long enough before its end.
     */
    private void sawTheNetworkWork(long answeredAt) {
        for (Iterator<Map.Entry<String, long[]>> it = silentUntil.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, long[]> e = it.next();
            final long[] silent = e.getValue();
            if (answeredAt > silent[0] && answeredAt <= silent[1] - NETWORK_PROOF_MS) {
                maybeOutage.remove(e.getKey());
                it.remove();
            } else if (answeredAt - silent[1] > WATCHDOG_MS) {
                it.remove();
            }
        }
    }

    /** For how long a check of the proxy has been running, in ms; 0: none runs. */
    public long runningFor(SharedConfig.ProxyInfo info) {
        final long[] since = info == null || info.settings == null ? null : runningSince.get(ProxyListsStore.identity(info.settings));
        return since == null ? 0 : SystemClock.elapsedRealtime() - since[0];
    }

    /** Elapsed time of the last answer of any proxy: the network worked then; -1: none since the app started. */
    public long lastAnswerAt() {
        return lastAnswerAt;
    }

    /** Whether the proxy's last finished check answered (false when it failed, or when there was none yet). */
    public boolean lastResultOk(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return false;
        }
        final Boolean ok = lastResults.get(ProxyListsStore.identity(info.settings));
        return ok != null && ok;
    }

    private void countResult(String id, boolean ok) {
        final Long n = resultCounts.get(id);
        resultCounts.put(id, n == null ? 1 : n + 1);
        lastResults.put(id, ok);
    }

    /** A short, stable label of a proxy for the debug log (not its address or secret). */
    public static String tag(String id) {
        return Integer.toHexString(id.hashCode());
    }

    /** What was learned about one kind of network (Wi-Fi, mobile data, roaming) does not hold on another. */
    private void forgetOtherNetwork() {
        final int network = pace != null ? ApplicationLoader.getAutodownloadNetworkType() : paceNetwork;
        if (network != paceNetwork) {
            paceNetwork = network;
            pace.reset();
        }
    }

    private void pump() {
        forgetOtherNetwork();
        boolean free;
        do {
            free = false;
            for (String id : queue.dispatch(SystemClock.elapsedRealtime())) {
                free |= !start(id);
            }
        } while (free); // what could not be checked has left its place to the next
        // At a reduced pace a check that is silent for too long stops counting, though it has not ended: look again then.
        AndroidUtilities.cancelRunOnUIThread(pumpAgain);
        final long look = queue.nextLookMs(SystemClock.elapsedRealtime());
        if (look >= 0) {
            AndroidUtilities.runOnUIThread(pumpAgain, look + 20);
        }
    }

    private void pumpSoon() {
        if (!pumpPosted) {
            pumpPosted = true;
            AndroidUtilities.runOnUIThread(pumpSoon, START_DELAY_MS);
        }
    }

    /** Whether checks run on tgnet's MTProto engine, where the check of a dead proxy always takes its whole 10 s. */
    public boolean runsOnEngine() {
        return pace != null;
    }

    /** A list of some size was downloaded at once: the link is no slow one, so silence is the proxies' own (R189). */
    public void linkIsQuick() {
        if (pace != null) {
            forgetOtherNetwork(); // first: this is about the network as it is now
            final int before = pace.limit();
            pace.linkIsQuick(SystemClock.elapsedRealtime());
            logPace(before); // the places this frees are taken by requestSweep, which every update of a list calls (R198)
        }
    }

    private void logPace(int before) {
        if (pace != null && pace.limit() != before) {
            FileLog.d("proxy lists: " + pace.limit() + " checks at once from now on (" + before + " before)");
        }
    }

    /** @return false if there is nothing to check: its place is free again */
    private boolean start(String id) {
        final List<SharedConfig.ProxyInfo> infos = pending.get(id);
        if (infos == null || infos.isEmpty() || !infos.get(0).settings.isValid()) {
            // checkProxy() returns without ever calling back for invalid settings: never hold a slot for it, and tell
            // whoever waits for it (ProxyRotationController) that there is no answer.
            pending.remove(id);
            secondTries.remove(id);
            othersAsked.remove(id);
            queue.finished(id);
            answered(id, -1);
            if (infos != null) {
                for (SharedConfig.ProxyInfo info : infos) {
                    info.checking = false;
                }
                for (SharedConfig.ProxyInfo info : infos) {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
                }
            }
            return false;
        }
        if (!checkNowPending.contains(id)) {
            inPlace.remove(id); // a check of another kind: the order may follow its answer
        }
        appeals.remove(id); // it is asked again anyway
        final int token = ++nextToken;
        tokens.put(id, token);
        runningSince.put(id, new long[]{SystemClock.elapsedRealtime(), 0, queue.runningCount() - 1});
        for (SharedConfig.ProxyInfo info : infos) {
            markChecking(info);
        }
        FileLog.d("proxy lists: check " + tag(id) + " started (running " + queue.runningCount() + ", queued " + queue.queuedCount() + ")" + (secondTries.contains(id) ? ", second try" : ""));
        final ProxySettings settings = infos.get(0).settings;
        if (queue.runningPriority(id) != CheckQueue.Priority.FAILOVER && isInUse(id) && connectionUp()) {
            askTheConnection(id, () -> AndroidUtilities.runOnUIThread(() -> onWatchdog(id, token), WITNESSED_MS));
        }
        final boolean longCheck = askedAtLength.remove(id) | queue.runningPriority(id) == CheckQueue.Priority.FAILOVER | checkNowPending.contains(id);
        if (longCheck) {
            longChecks.add(id);
        } else {
            longChecks.remove(id);
        }
        final int questions = longCheck ? CheckAnswer.HOLD_QUESTIONS : CheckAnswer.QUESTIONS;
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        final boolean worked = meta != null && meta.lastOkAt > 0 && !ProxyHealth.lastCheckFailed(meta);
        final Integer within = firstAnswerWithin.remove(id);
        // Not with the proxy in use: auto-switch's round begins when its timeout runs out, and this very check is to tell by then (REVIEW R207).
        // Nor when the user asks for this one, nor for the try that decides (REVIEW R263): some need 7 s until their port opens, and are quick from then on.
        final boolean patient = worked || isInUse(id) || checkNowPending.contains(id) || secondTries.contains(id);
        final int timeout = within != null ? within : !patient && pace != null && pace.staysQuick(SystemClock.elapsedRealtime()) ? IMPATIENT_MS : 0;
        if (ProxyHosts.hasName(settings)) {
            ProxyHosts.getInstance().check(UserConfig.selectedAccount, settings, pace != null && pace.limit() < CheckQueue.MAX_IN_FLIGHT_ENGINE, questions, timeout,
                    (answer, beganAt) -> onResult(id, token, answer, beganAt));
        } else {
            ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, questions, timeout,
                    time -> AndroidUtilities.runOnUIThread(() -> onResult(id, token, time, 0)));
        }
        AndroidUtilities.runOnUIThread(() -> onWatchdog(id, token), WATCHDOG_MS);
        return true;
    }

    /**
     * @param answer a {@link CheckAnswer}
     * @param beganAt when the exchange that answered had begun, if that was after the check's start (it has a name: ProxyHosts), else 0
     */
    private void onResult(String id, int token, long answer, long beganAt) {
        final Integer current = tokens.get(id);
        if (current == null || current != token) {
            return; // answered after the watchdog freed the slot
        }
        tokens.remove(id);
        // Failover may have asked for it while it ran for a screen: then its answer is failover's, with no second try.
        final CheckQueue.Priority priority = queue.runningPriority(id), others = othersAsked.remove(id);
        final boolean secondTry = secondTries.remove(id);
        final boolean longCheck = longChecks.remove(id), breaks = CheckAnswer.breaks(answer);
        final long time = breaks || answer >= 0 ? CheckAnswer.ping(answer) : -1;
        noteBriefAnswer(id, answer, time != -1);
        if (longCheck && time != -1) {
            noteLongCheck(id, answer);
        }
        final long[] ran = runningSince.remove(id);
        final long end = SystemClock.elapsedRealtime();
        if (time != -1 && ran != null) {
            // DNS, or a blocked address of the same proxy, had taken the time before; and what came after its first answer (R250),
            // our further questions: neither is the link's.
            ran[0] = Math.min(end, Math.max(ran[0], beganAt) + CheckAnswer.furtherMs(answer));
            queue.beganAt(id, ran[0]);
        }
        if (time == -1 && ran != null && end - ran[0] >= NETWORK_PROOF_MS && (ran[1] == 0 || end - ran[1] < NETWORK_PROOF_MS)) {
            maybeOutage.add(id);
            silentUntil.put(id, new long[]{ran[0], end});
        } else {
            maybeOutage.remove(id); // it answered, was refused, or was silent while the network was seen working
        }
        if (maybeOutage.contains(id) && Math.max(ran[2], queue.runningCount() - 1) >= COMPANY) {
            silentTogether.add(id);
        } else {
            silentTogether.remove(id);
        }
        if (time == -1) {
            failedInARow++;
        }
        final boolean worked = end - lastAnswerAt <= JUST_BEFORE_MS; // another proxy answered a moment ago
        final boolean connected = up && connectionUp() && ran != null && upSince <= ran[0]; // Telegram has been, all the while
        final boolean silent = time == -1 && ran != null && end - ran[0] >= NETWORK_PROOF_MS; // else it was refused, or there is no such name
        final long attempt = attemptSince;
        final boolean answeredBefore = inUseAnswered && isInUse(id);
        final boolean worksAllTheSame = time == -1 && priority != CheckQueue.Priority.FAILOVER && ran != null && overTheConnection(id, ran[0]) > 0;
        final boolean inUseFailed = time == -1 && !worksAllTheSame && id.equals(askedInUse) && (answeredBefore || doubt == Doubt.NOBODYS && (isInUse(id) || !connectionUp()));
        final List<SharedConfig.ProxyInfo> infos = pending.remove(id);
        final boolean gone = infos == null || infos.isEmpty(); // deleted while its check ran
        final int before = pace != null ? pace.limit() : 0;
        queue.finished(id, end, time != -1);
        logPace(before);
        if (time != -1 && ran != null && !gone) {
            noteLongOne(infos.get(0).settings, end - ran[0]);
            noteProof(infos.get(0).settings, end - ran[0]);
        } else {
            askForProof();
        }
        if (time != -1) {
            sawTheNetworkWork(end - CheckAnswer.furtherMs(answer));
            onAnswer(id, infos, time);
        } else if (worksAllTheSame && !gone) {
            FileLog.d("proxy lists: check " + tag(id) + " failed, and Telegram's own connection through it answers");
            maybeOutage.remove(id);
            silentUntil.remove(id);
            silentTogether.remove(id);
            onAnswer(id, infos, overTheConnection(id, ran[0]));
        } else if (gone) {
            forget(id);
        } else if (priority != CheckQueue.Priority.FAILOVER && !secondTry && !knownToFail(id)) {
            // Round 12: it did not fail before. One more try first, a little later and once the network has shown it
            // works; the row stays "Checking" meanwhile.
            FileLog.d("proxy lists: check " + tag(id) + " failed; a second try before it counts");
            retries.put(id, new Retry(SystemClock.elapsedRealtime(), priority, infos));
            scheduleRetryPoll(RETRY_DELAY_MS);
            tellScreens(); // its row stays as it is, but it is no longer the fastest (R200)
        } else if (priority == CheckQueue.Priority.FAILOVER) {
            // Auto-switch checks while the connection is in trouble, when a stalled network fails every check: the
            // row shows the failure and auto-switch decides on it, but it is not stored against the proxy (round 12).
            FileLog.d("proxy lists: check " + tag(id) + " failed (auto-switch, not stored)");
            failedUnstored(id);
            // The proxy screen shows it, too, whether it has asked or not (REVIEW R215: auto-switch had gone through a list in an
            // outage, and long after it the open screen said Unavailable for every one of them).
            if (others != null || screen != null) {
                judge(id, others != null ? others : CheckQueue.Priority.SWEEP, infos, knownToFail(id), worked, connected, silent);
            }
            show(id, infos, -1);
        } else {
            FileLog.d("proxy lists: check " + tag(id) + " failed" + (secondTry ? " again" : ""));
            failedUnstored(id);
            judge(id, priority, infos, true, worked, connected, silent);
            show(id, infos, -1);
        }
        if (!retries.containsKey(id)) {
            askedByUser.remove(id);
        }
        pump();
        if (!retries.isEmpty() && queue.runningCount() == 0 && queue.queuedCount() == 0) {
            scheduleRetryPoll(0); // nothing left that could show the network works: look for it now (R192)
        }
        if (time == -1 && !worksAllTheSame && priority != CheckQueue.Priority.FAILOVER && nothingAnswers()) {
            // R195: the lists' sources may have others. (Auto-switch, off unless turned on, does this by rules of its own.)
            if (autoTest == AUTO_TEST_ALL_LISTS) {
                ProxyListsController.getInstance().onNothingAnswers(false);
            } else {
                ProxyListsController.getInstance().updateEarly(shownList); // what another one brings would not be tested now
            }
            lookAtTheOthers();
        }
        if (inUseFailed && attemptSince == attempt) { // and auto-switch has not found another meanwhile
            doubtedBefore = answeredBefore ? attemptSince : troubleSince;
            if (answeredBefore) {
                inUseAnswered = false;
            }
            doubt = Doubt.ON_SCREEN; // R200: another one has to take its place: do those on screen still work?
            failedInARow = 0;        // counted from here on, for lookAtTheOthers()
            tellScreens();
        }
        askOnceMore();
        proveTheFastest();
    }

    /**
     * REVIEW R264: Telegram's own connection is a witness, too. A check makes a connection of its own, and there are proxies and networks that let
     * nobody have a second one, or lose the first packets of every new one: then "No answer" was said of the very proxy that Telegram was connected
     * through. So while that one is checked, a small question goes over the connection that is there, and if only that is answered, the proxy works.
     * The same when the connection has held for half a minute, and the row says something else.
     */
    private void askTheConnection(String id, Runnable whenAnswered) {
        final int account = UserConfig.selectedAccount;
        if (!UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        final long asked = SystemClock.elapsedRealtime();
        ConnectionsManager.getInstance(account).sendRequest(new TLRPC.TL_help_getNearestDc(), (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            final long now = SystemClock.elapsedRealtime();
            if (response == null || now - asked > OVER_THE_CONNECTION_MS || asked < inUseSince || !isInUse(id)) {
                return; // another proxy may have brought it
            }
            answeredOver.put(id, new long[]{now, now - asked});
            if (whenAnswered != null) {
                whenAnswered.run();
            }
        }));
    }

    /**
     * @return the ping to show for a proxy that has answered over Telegram's own connection since then, or 0. A check opens a connection first: its time is
     * that of two round trips, or of three with fake TLS; this one has to stand beside those of the others.
     */
    private long overTheConnection(String id, long since) {
        final long[] answer = answeredOver.get(id);
        if (answer == null || answer[0] < since || !isInUse(id)) {
            return 0;
        }
        final ProxySettings settings = SharedConfig.currentProxy.settings;
        return Math.max(1, answer[1] * (settings.getType() == ProxySettings.Type.MTPROTO && ProxyLink.isFakeTls(settings.getSecret()) ? 3 : 2));
    }

    /** Telegram's connection has held for a while. Does the row of the proxy in use still say that it does not work? */
    private void compareWithTheConnection() {
        final SharedConfig.ProxyInfo inUse = SharedConfig.isProxyEnabled() ? SharedConfig.currentProxy : null;
        if (inUse == null || inUse.available || inUse.checking || !connectionHolds()) {
            return;
        }
        final String id = ProxyListsStore.identity(inUse.settings);
        final long since = SystemClock.elapsedRealtime();
        askTheConnection(id, () -> {
            if (!inUse.available && !inUse.checking && !isWaitedFor(id) && inUse == SharedConfig.currentProxy) {
                FileLog.d("proxy lists: " + tag(id) + " was Unavailable, and Telegram's connection through it holds");
                maybeOutage.remove(id);
                onAnswer(id, new ArrayList<>(Collections.singletonList(inUse)), overTheConnection(id, since));
            }
        });
    }

    /**
     * A check has failed, though not without an answer (REVIEW R263): one to four came, now or at the first try a moment ago, and then the connection
     * was silent. Telegram gets nothing through such a proxy (none of 34 answers in three minutes, behind the filter in Iran), so it is Unavailable;
     * but whoever asks with Check Now is not told that it does not answer.
     */
    private void noteBriefAnswer(String id, long answer, boolean ok) {
        final long[] before = brief.get(id);
        if (CheckAnswer.isWeak(answer)) {
            brief.put(id, new long[]{SystemClock.elapsedRealtime(), CheckAnswer.ping(answer)});
        } else if (ok || before != null && SystemClock.elapsedRealtime() - before[0] >= WATCHDOG_MS) {
            brief.remove(id);
        }
    }

    /** How long the first answer took of a proxy whose last check failed, and that had answered before its connection fell silent; 0: it did not. */
    public long answeredBriefly(SharedConfig.ProxyInfo info) {
        final long[] answer = info == null || info.available ? null : brief.get(ProxyListsStore.identity(info.settings));
        return answer != null && SystemClock.elapsedRealtime() - answer[0] < WATCHDOG_MS ? Math.max(1, answer[1]) : 0;
    }

    private void onAnswer(String id, List<SharedConfig.ProxyInfo> infos, long time) {
        FileLog.d("proxy lists: check " + tag(id) + " ok, " + time + " ms");
        networkWorks(time);
        oneMoreTry.remove(id);
        if (infos != null && !infos.isEmpty()) { // else it was deleted while its check ran: it shows that the network works, no more
            unstoredFailures.remove(id);
            lastAnswered = infos.get(0).settings;
            countResult(id, true);
            store(id, System.currentTimeMillis(), time);
            show(id, infos, time);
            if (isInUse(id)) {
                attemptSince = SystemClock.elapsedRealtime(); // it works; if Telegram has no connection all the same, it is asked again
                inUseAnswered = true;
                lookAtTheOneInUse();
            }
        }
        dispatchRetries(); // the network works: second tries may go
    }

    /**
     * What becomes of a failure that shows already. A first one waits for the network, and then has its second try. The last one
     * (the second, or the only one of a proxy known to fail) is a verdict if the network worked. Otherwise the proxy may have
     * met another outage, as a phone does that comes from one tunnel into the next (REVIEW R216). Then the proxy that answered
     * last is asked at once, by itself: if the network turns out to have worked ({@link #workedFrom}), the failure stands after
     * all, and if not, the proxy has one more try once it does. Nobody is asked while Telegram is connected: time will tell.
     * And if DNS was silent all the time, nobody has asked the proxy anything (REVIEW R246): it has one more try as well.
     */
    private void judge(String id, CheckQueue.Priority priority, List<SharedConfig.ProxyInfo> infos, boolean last, boolean worked, boolean connected, boolean silent) {
        final boolean unasked = silent && !oneMoreTry.contains(id) && ProxyHosts.getInstance().isUnknown(infos.get(0).settings);
        if (last && worked && !unasked) {
            stands(id, infos, SystemClock.elapsedRealtime());
            return;
        }
        final Retry r = new Retry(SystemClock.elapsedRealtime(), priority, infos);
        r.shown = true;
        r.last = last && ApplicationLoader.isNetworkOnline(); // a failure that ends without a network says nothing, whoever answers later
        r.connected = r.last && connected && !unasked;
        r.unasked = unasked;
        retries.put(id, r);
        scheduleRetryPoll(r.connected ? NOTICE_MS : RETRY_DELAY_MS);
        final ProxySettings settings = r.last && !r.connected && !unasked && r.failedAt >= signAskedAt + SIGN_MS ? knownToWork() : null;
        if (settings != null) {
            signAskedAt = r.failedAt;
            FileLog.d("proxy lists: an outage? asking " + tag(ProxyListsStore.identity(settings)));
            ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
                signAskedAt = NEVER;
                if (time != -1) {
                    onLookAnswered(settings, r.failedAt, time);
                }
            }));
        }
    }

    /**
     * Whom to ask whether the network works: the proxy that answered last. If none has yet, as after the app's start, one that
     * works as far as is known: while its result is young nobody asks it, and where all others were dead the app went on asking
     * those, every minute (REVIEW R222). Not the one in use: if that works, Telegram is connected. Nor one that is being asked,
     * or waits for its second try: its row still shows the last result.
     */
    private ProxySettings knownToWork() {
        if (lastAnswered != null) {
            return lastAnswered;
        }
        if (autoTest == AUTO_TEST_OFF) {
            return null; // nobody is asked whom the user has not asked for, not for this either (R258)
        }
        SharedConfig.ProxyInfo best = null;
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            final SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            if (info.available && !info.checking && info != SharedConfig.currentProxy && (best == null || info.availableCheckTime > best.availableCheckTime)) {
                best = info;
            }
        }
        return best == null ? null : best.settings;
    }

    /** The failure is the proxy's own: now it is stored. */
    private void stands(String id, List<SharedConfig.ProxyInfo> infos, long failedAt) {
        final ListsState.ProxyMeta before = ProxyListsStore.meta(id, false);
        final int failures = before == null ? 0 : before.failStreak;
        if (failures < SURELY_DEAD || maybeOutage.contains(id)) {
            final Retry r = new Retry(failedAt, CheckQueue.Priority.SWEEP, new ArrayList<>(infos));
            r.doubtful = failedAt - longAnswerAt <= NEAR_MS || failures < SURELY_DEAD && silentTogether.contains(id);
            r.failures = failures;
            r.lastOkAt = before == null ? 0 : before.lastOkAt;
            appeals.put(id, r);
        }
        oneMoreTry.remove(id);
        askedByUser.remove(id);
        unstoredFailures.remove(id);
        store(id, System.currentTimeMillis(), -1);
    }

    /** How long an answer took, from the start of its check. A WEB proxy's takes long by nature. */
    private void noteLongOne(ProxySettings settings, long took) {
        if (settings.getType() == ProxySettings.Type.WEB || took < (runsOnEngine() ? LONG_MS : LONG_MS / 2)) {
            return;
        }
        longAnswerAt = SystemClock.elapsedRealtime();
        for (Retry r : appeals.values()) {
            r.doubtful |= longAnswerAt - r.failedAt <= NEAR_MS;
        }
    }

    /** The next of the {@link #appeals}, if nothing else runs or is about to, and the network works. */
    private void askOnceMore() {
        final long now = SystemClock.elapsedRealtime();
        if (screen == null || now - appealSince < WATCHDOG_MS || queue.runningCount() > 0 || queue.queuedCount() > 0 || !retries.isEmpty()
                || !seemsToWork()) {
            return;
        }
        String next = null; // the one that worked at its last check first, the latest one: of the others most are dead
        Retry best = null;
        for (Iterator<Map.Entry<String, Retry>> it = appeals.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Retry> e = it.next();
            final Retry r = e.getValue();
            if (r.asked || !r.doubtful && now - r.failedAt > NEAR_MS) {
                it.remove(); // the engine has never said how that ended (WATCHDOG_MS), or nothing speaks for a mistake
            } else if (r.doubtful && (best == null || r.failures < best.failures || r.failures == best.failures && r.lastOkAt > best.lastOkAt)) {
                next = e.getKey();
                best = r;
            }
        }
        if (best == null) {
            return;
        }
        final String id = next;
        final Retry r = best;
        final ProxySettings settings = r.infos.get(0).settings;
        appealSince = now;
        r.asked = true;
        FileLog.d("proxy lists: is it dead? asking " + tag(id) + " once more, by itself");
        ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
            if (appealSince == now) {
                appealSince = NEVER;
            }
            appealsInVain = time == -1 ? appealsInVain + 1 : 0;
            if (appeals.get(id) == r) { // else it has been asked again meanwhile, and that answer counts
                if (time == -1 && !r.last && !seemsToWork()) {
                    r.last = true; // the network has gone away in the middle: it has one more turn
                    r.asked = false;
                } else {
                    appeals.remove(id);
                }
                if (time != -1) {
                    maybeOutage.remove(id);
                    inPlace.remove(id); // as in start()
                    onAnswer(id, r.infos, time);
                }
            }
            if (appealsInVain >= MOST_IN_VAIN) {
                appeals.clear();
                appealsInVain = 0;
            }
            askOnceMore();
        }));
    }

    /** The network, as far as is known without asking for it. */
    private boolean seemsToWork() {
        return connectionUp() || SystemClock.elapsedRealtime() - lastAnswerAt <= NEAR_MS;
    }

    /** A failure that shows but is not stored: the network may be to blame, not the proxy. */
    private void failedUnstored(String id) {
        final long[] last = unstoredFailures.get(id);
        unstoredFailures.put(id, new long[]{System.currentTimeMillis(), SystemClock.elapsedRealtime(), last == null ? 1 : last[2] + 1});
        countResult(id, false);
    }

    private static boolean knownToFail(String id) {
        return ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id, false));
    }

    private void store(String id, long nowWall, long time) {
        try {
            // Health first: ProxyRotationController reads it when it hears proxyCheckDone.
            ProxyHealth.applyCheck(ProxyListsStore.meta(id, true), nowWall, time == -1 ? -1 : time);
            if (!savePending) {
                savePending = true;
                AndroidUtilities.runOnUIThread(saveRunnable, SAVE_DELAY_MS);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    /**
     * The rows show the result, and who waits for it with "Check Now" is told. They are taken off the list first (REVIEW R224):
     * who hears of a result may ask for the proxy again and drop that at once, as auto-switch did, and then they were gone.
     */
    private void show(String id, List<SharedConfig.ProxyInfo> infos, long time) {
        final List<Utilities.Callback<Long>> waiters = answerWaiters.remove(id);
        apply(infos, time);
        checkNowPending.remove(id);
        tell(waiters, time);
    }

    private static void apply(List<SharedConfig.ProxyInfo> infos, long time) {
        if (infos == null || infos.isEmpty()) {
            return;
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

    private void scheduleRetryPoll(long delay) {
        final long at = SystemClock.elapsedRealtime() + delay;
        if (retryPollAt == 0 || at < retryPollAt) {
            AndroidUtilities.cancelRunOnUIThread(retryPoll);
            retryPollAt = at;
            AndroidUtilities.runOnUIThread(retryPoll, delay);
        }
    }

    /**
     * Second tries go once their delay has passed and the network has shown it works since their failure: another
     * check answered, or Telegram is connected. Until then they wait; what waits for long shows its failure (R192).
     */
    private void dispatchRetries() {
        AndroidUtilities.cancelRunOnUIThread(retryPoll);
        retryPollAt = 0;
        if (retries.isEmpty()) {
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        final boolean connected = connectionUp();
        long next = Long.MAX_VALUE;
        boolean started = false;
        boolean waiting = false;
        final List<String> unconfirmed = new ArrayList<>();
        final List<SharedConfig.ProxyInfo> unconfirmedRows = new ArrayList<>();
        final List<SharedConfig.ProxyInfo> standing = new ArrayList<>();
        for (Iterator<Map.Entry<String, Retry>> it = retries.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Retry> e = it.next();
            final String id = e.getKey();
            final Retry r = e.getValue();
            if (r.last && !r.unasked) {
                r.connected &= connected && upSince < r.failedAt; // else it had not noticed the outage yet
                final boolean answered = lastAnswerAt >= r.failedAt, holds = r.connected && now >= r.failedAt + NOTICE_MS;
                if (holds || (oneMoreTry.contains(id) ? answered || connected : answered && workedFrom <= r.failedAt)) {
                    it.remove();
                    stands(id, r.infos, r.failedAt);
                    standing.addAll(r.infos);
                    continue;
                }
            }
            final long due = r.failedAt + (r.connected ? NOTICE_MS : RETRY_DELAY_MS);
            if (now < due) {
                next = Math.min(next, due);
                continue;
            }
            if (!connected && lastAnswerAt <= r.failedAt) {
                waiting = true; // no sign of a working network since it failed
                if (r.shown) {
                    continue;
                }
                if (now < r.failedAt + UNCONFIRMED_MS) {
                    next = Math.min(next, r.failedAt + UNCONFIRMED_MS);
                    continue;
                }
                r.shown = true;
                failedUnstored(id);
                unconfirmed.add(id);
                unconfirmedRows.addAll(r.infos);
                continue;
            }
            it.remove();
            if (r.last) {
                oneMoreTry.add(id);
            }
            final List<SharedConfig.ProxyInfo> infos = pendingInfos(id);
            for (SharedConfig.ProxyInfo info : r.infos) {
                addInfo(infos, info);
                markChecking(info);
            }
            secondTries.add(id);
            // A row on screen when it failed, in a tab that the user has left since: no longer ahead of the others (R203).
            final boolean left = r.priority == CheckQueue.Priority.VISIBLE && !queue.isInFront(id);
            enqueue(id, infos.get(0).settings, left ? CheckQueue.Priority.SWEEP : r.priority, System.currentTimeMillis(), 0, 0L);
            started = true;
        }
        if (waiting) {
            next = Math.min(next, lookForTheNetwork(now));
        }
        if (!retries.isEmpty()) {
            scheduleRetryPoll(Math.max(500, next - now));
        }
        if (started) {
            pump();
        }
        if (!standing.isEmpty()) {
            FileLog.d("proxy lists: the network worked: " + standing.size() + " failures stand");
            apply(standing, -1); // they show already; now they are stored, and "Remove Unavailable" counts them
        }
        if (!unconfirmed.isEmpty()) { // last: who hears of it may ask for checks
            FileLog.d("proxy lists: nothing answers: " + unconfirmed.size() + " failures shown, not stored");
            final List<List<Utilities.Callback<Long>>> waiters = new ArrayList<>(); // as in show()
            for (String id : unconfirmed) {
                waiters.add(answerWaiters.remove(id));
            }
            apply(unconfirmedRows, -1);
            for (int i = 0; i < unconfirmed.size(); i++) {
                checkNowPending.remove(unconfirmed.get(i));
                tell(waiters.get(i), -1);
            }
        }
        askOnceMore(); // of those that stand now, if nothing else is left to do
    }

    /** A check was answered: second tries may go. */
    private void networkWorks(long time) {
        lastAnswerAt = SystemClock.elapsedRealtime();
        workedFrom = lastAnswerAt - time - JUST_BEFORE_MS;
        failedInARow = 0;
        for (long[] check : runningSince.values()) {
            if (check[1] == 0) {
                check[1] = lastAnswerAt;
            }
        }
        looks = 0;
        nextLookAt = 0;
    }

    /**
     * R192: second tries wait for a sign that the network works, and once nothing else is left to check, none would come.
     * A blocked proxy takes the engine's whole 10 s to fail, so a list's last failures come after its last answer: on the
     * login screen of a filtered network the card said "Checking 91/100" for ever, and the list never sorted (emulator
     * run 50925536354). So three proxies are asked, only to see whether one answers: the one that answered last, and two
     * of those that wait, in turn. Only while a proxy screen is in front of the user, and once a minute while nothing
     * answers; on another network (Wi-Fi instead of mobile data, or a network again after none) within 10 s, because that
     * one may work.
     * @return when to come back (elapsed)
     */
    private long lookForTheNetwork(long now) {
        if (screen == null || queue.runningCount() > 0 || queue.queuedCount() > 0 || now < signAskedAt + SIGN_MS) { // it is being asked
            return now + RETRY_POLL_MS;
        }
        final int network = ApplicationLoader.isNetworkOnline() ? ApplicationLoader.getAutodownloadNetworkType() : -1;
        if (network != lookedOn) {
            lookedOn = network;
            looks = 0;
            nextLookAt = 0;
        }
        if (now < nextLookAt) {
            return Math.min(nextLookAt, now + RETRY_POLL_MS);
        }
        final Map<String, ProxySettings> ask = new LinkedHashMap<>(); // of WEB proxies one at most: they are checked in a row
        final ProxySettings known = knownToWork();
        if (known != null && (known.getType() != ProxySettings.Type.WEB || looks % 2 == 0)) { // else no other WEB proxy would have a turn
            ask.put(lookKey(known), known);
        }
        final List<Retry> waiting = new ArrayList<>(retries.values());
        Collections.sort(waiting, (a, b) -> Integer.compare(a.looks, b.looks)); // each has its turn, also those of a kind that is asked one by one
        for (Retry r : waiting) {
            final ProxySettings settings = r.infos.get(0).settings;
            if (ask.size() < LOOK_AT && !ask.containsKey(lookKey(settings))) {
                ask.put(lookKey(settings), settings);
                r.looks++;
            }
        }
        looks++;
        nextLookAt = now + LOOK_GAP_MS * Math.min(3, looks);
        final StringBuilder tags = new StringBuilder();
        for (ProxySettings settings : ask.values()) {
            tags.append(' ').append(tag(ProxyListsStore.identity(settings)));
        }
        FileLog.d("proxy lists: does the network work? asking" + tags);
        for (ProxySettings settings : ask.values()) {
            ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
                if (time != -1) {
                    onLookAnswered(settings, now, time);
                }
            }));
        }
        return Math.min(nextLookAt, now + RETRY_POLL_MS);
    }

    /**
     * The network works, and so does this proxy: the look was its second try as well. Until REVIEW R199 only the first was
     * noted, and the row went on saying Unavailable until its turn came behind a hundred dead ones, for up to two minutes.
     */
    private void onLookAnswered(ProxySettings settings, long askedAt, long time) {
        final long took = SystemClock.elapsedRealtime() - askedAt;
        noteLongOne(settings, took);
        if (took <= CheckPace.QUICK_MS) {
            linkIsQuick(); // as any quick answer shows: the others' second tries go at full speed
            noteProof(settings, 0);
        }
        final String id = ProxyListsStore.identity(settings);
        final Retry waiting = retries.remove(id);
        if (waiting == null) { // asked because it had answered last, or the user has asked for it again meanwhile
            networkWorks(time);
            dispatchRetries();
            return;
        }
        maybeOutage.remove(id);
        if (!checkNowPending.contains(id)) {
            inPlace.remove(id); // as in start()
        }
        onAnswer(id, waiting.infos, time);
    }

    private void noteProof(ProxySettings settings, long took) {
        if (took <= CheckPace.QUICK_MS && settings.getType() != ProxySettings.Type.WEB) {
            provenBy = settings;
        }
    }

    /** By itself, not through the queue or on its row: only how quickly it answers matters here. */
    private void askForProof() {
        if (pace == null || !pace.inDoubt() || proofAsked) {
            return;
        }
        if (provenBy == null) {
            disprove();
            return;
        }
        proofAsked = true;
        final ProxySettings settings = provenBy;
        final long askedAt = SystemClock.elapsedRealtime();
        FileLog.d("proxy lists: several are silent: is the link still quick? asking " + tag(ProxyListsStore.identity(settings)));
        ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
            if (time != -1) {
                onLookAnswered(settings, askedAt, time);
            }
        }));
        AndroidUtilities.runOnUIThread(proofOver, CheckPace.QUICK_MS);
    }

    private void disprove() {
        if (pace.inDoubt()) { // else it has answered in time (linkIsQuick)
            FileLog.d("proxy lists: it is not");
            pace.disprove();
        }
    }

    private static String lookKey(ProxySettings settings) {
        return settings.getType() == ProxySettings.Type.WEB ? "web" : ProxyListsStore.identity(settings);
    }

    private void onWatchdog(String id, int token) {
        final Integer current = tokens.get(id);
        if (current == null || current != token) {
            return;
        }
        tokens.remove(id);
        final long[] ran = runningSince.remove(id);
        secondTries.remove(id);
        othersAsked.remove(id);
        final List<SharedConfig.ProxyInfo> infos = pending.remove(id);
        // Without the engine the check of a proxy that lets nobody have a second connection has no end: it connects again and again, and never gets to ask.
        // The connection that Telegram has through it is the witness then, too (REVIEW R264).
        final long over = ran == null || infos == null || infos.isEmpty() || queue.runningPriority(id) == CheckQueue.Priority.FAILOVER ? 0 : overTheConnection(id, ran[0]);
        queue.finished(id);
        if (over > 0) {
            FileLog.d("proxy lists: check " + tag(id) + " has no end, and Telegram's own connection through it answers");
            onAnswer(id, infos, over);
            pump();
            return;
        }
        FileLog.d("proxy lists: no answer to a proxy check within " + WATCHDOG_MS + " ms");
        answered(id, -1);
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
