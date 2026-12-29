package org.telegram.messenger;

import android.app.Activity;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.CuratorCheck;
import org.telegram.utils.proxy.lists.FailoverPlanner;
import org.telegram.utils.proxy.lists.FetchPolicy;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListDocument;
import org.telegram.utils.proxy.lists.ListDocumentParser;
import org.telegram.utils.proxy.lists.ListFetcher;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.MembershipGate;
import org.telegram.utils.proxy.lists.NameSanitizer;
import org.telegram.utils.proxy.lists.ProxyHealth;
import org.telegram.utils.proxy.lists.ProxyLink;
import org.telegram.utils.proxy.lists.ProxyListCard;
import org.telegram.utils.proxy.lists.ProxyListLink;
import org.telegram.utils.proxy.lists.QueryParams;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.Bulletin;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Proxy Lists (SPEC §5): adding URL lists, refreshing them in the foreground, and merging them into
 * SharedConfig.proxyList. Network and parsing run in the background, each download on a thread of its own (R201); every
 * change to the proxy collection happens on the UI thread, in one step, and stale results are dropped by a per-list
 * generation counter (§5.3).
 */
public final class ProxyListsController {

    /** Why an add or an update did not succeed, with the details the message and the log need. */
    public static final class Problem {
        public final FetchPolicy.Failure failure;
        public final FetchPolicy.NetworkKind kind;   // for NETWORK, else null
        public final int httpCode;                   // for HTTP, else 0 or -1
        public final long retryAfterMs;              // server-requested wait, -1 if none

        Problem(FetchPolicy.Failure failure, FetchPolicy.NetworkKind kind, int httpCode, long retryAfterMs) {
            this.failure = failure;
            this.kind = kind;
            this.httpCode = httpCode;
            this.retryAfterMs = retryAfterMs;
        }

        static Problem of(FetchPolicy.Failure failure) {
            return new Problem(failure, null, 0, -1);
        }

        /** Stored as ListInfo.lastError, e.g. "NETWORK/TIMEOUT" or "HTTP/429": language-independent. */
        String code() {
            if (failure == FetchPolicy.Failure.NETWORK) {
                return failure.name() + "/" + (kind != null ? kind.name() : FetchPolicy.NetworkKind.OTHER.name());
            }
            if (failure == FetchPolicy.Failure.HTTP || failure == FetchPolicy.Failure.ACCESS_ENDED) {
                return failure.name() + "/" + httpCode;
            }
            return failure.name();
        }

        static Problem fromCode(String code) {
            if (TextUtils.isEmpty(code)) {
                return null;
            }
            try {
                final int slash = code.indexOf('/');
                final FetchPolicy.Failure failure = FetchPolicy.Failure.valueOf(slash < 0 ? code : code.substring(0, slash));
                final String detail = slash < 0 ? "" : code.substring(slash + 1);
                if (failure == FetchPolicy.Failure.NETWORK) {
                    return new Problem(failure, FetchPolicy.NetworkKind.valueOf(detail), -1, -1);
                }
                return new Problem(failure, null, detail.isEmpty() ? 0 : Integer.parseInt(detail), -1);
            } catch (RuntimeException e) {
                return null; // an older or unknown code: shown as nothing rather than as something wrong
            }
        }
    }

    public interface AddCallback {
        /**
         * @param list    the list (new, or the one that already existed), or null on failure
         * @param existed true if the link named a list that is already added
         * @param problem null on success
         * @param proxies proxies in the list after the merge
         */
        void onResult(ListsState.ListInfo list, boolean existed, Problem problem, int proxies);
    }

    public interface UpdateCallback {
        /** @param problem null on success; notModified: the server answered 304 */
        void onResult(ListsState.ListInfo list, Problem problem, boolean notModified);
    }

    private static final class FetchResult {
        boolean notModified;
        FetchPolicy.Failure failure;
        FetchPolicy.NetworkKind networkKind;
        int httpCode = -1;
        long retryAfterMs = -1;
        int attempts;
        boolean cameQuickly;    // a list of some size, at once: the link is no slow one (R189)
        ListDocument document;
        boolean viaMirror;
        String etag;
        String lastModified;
        // The document converted with the app's own rules (ProxySettings), in source order, deduplicated.
        final List<String> ids = new ArrayList<>();
        final Map<String, ProxySettings> settings = new HashMap<>();
        final Map<String, ListDocument.Entry> entries = new HashMap<>();

        Problem problem() {
            return new Problem(failure, networkKind, httpCode, retryAfterMs);
        }
    }

    private interface FetchDone {
        void run(FetchResult result);
    }

    private static volatile ProxyListsController instance;

    public static ProxyListsController getInstance() {
        ProxyListsController local = instance;
        if (local == null) {
            synchronized (ProxyListsController.class) {
                local = instance;
                if (local == null) {
                    instance = local = new ProxyListsController();
                }
            }
        }
        return local;
    }

    private static final int BACKGROUND_DOWNLOADS = 4;
    /** Background downloads (UI thread): how many run, and those that wait for their turn. */
    private int backgroundRunning;
    private final ArrayDeque<Runnable> backgroundWaiting = new ArrayDeque<>();
    private final Map<String, Integer> generations = new HashMap<>();
    /** The running download of each list (UI thread): a newer one, a removal or a closed sheet stops it (R182). */
    private final Map<String, ListFetcher.Cancel> downloads = new HashMap<>();
    /** The lists being updated. True: the user asked for it and waits, so a background update gives way to it (R196). */
    private final Map<String, Boolean> updating = new HashMap<>();
    private final Set<String> adding = new HashSet<>();
    private final Map<String, Long> lastManualUpdate = new HashMap<>();
    private final Map<String, Long> lastEarlyUpdate = new HashMap<>(); // elapsed (R195)
    private boolean resumed;
    private final Runnable dueCheck = this::checkDue;

    private ProxyListsController() {
    }

    /**
     * Each download has a thread of its own. What the user waits for starts at once (an add sheet's download, Add, Update
     * Now: REVIEW R184), background refreshes four at a time (R201): on a blocked or throttled host a download takes its
     * whole minute, and its mirrors one more, and with one thread for all, every list behind it waited for that, also
     * those whose hosts are fine. All at once would not do either: on a slow link each of twenty would miss its minute.
     */
    private void run(Runnable download, boolean userInitiated) {
        if (!userInitiated) {
            if (backgroundRunning >= BACKGROUND_DOWNLOADS) {
                backgroundWaiting.add(download);
                return;
            }
            backgroundRunning++;
        }
        final DispatchQueue thread = new DispatchQueue(userInitiated ? "proxyListsUserQueue" : "proxyListsQueue");
        thread.postRunnable(() -> {
            download.run();
            thread.recycle();
            if (!userInitiated) {
                AndroidUtilities.runOnUIThread(() -> {
                    backgroundRunning--;
                    if (!backgroundWaiting.isEmpty()) {
                        run(backgroundWaiting.poll(), false);
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ hooks called by existing Telegram code

    /** SharedConfig.saveProxyList(): our state goes into the same editor as "proxy_list". Never throws. */
    public static void writeStateInto(SharedPreferences.Editor editor) {
        try {
            ProxyListsStore.writeInto(editor);
        } catch (Throwable t) {
            FileLog.e(t); // "proxy_list" is still saved; reconcile() repairs the lists state on the next start
        }
    }

    /**
     * SharedConfig.addProxy() found the proxy already present: the user added it on purpose, so it is theirs too, in
     * My Proxies, or in the list of one's own whose Add Proxy they used (R141).
     */
    public static void onUserAddedExistingProxy(SharedConfig.ProxyInfo info) {
        try {
            final String id = ProxyListsStore.identity(info.settings);
            final String target = addTargetListId != null && isManual(ProxyListsStore.get().list(addTargetListId)) ? addTargetListId : ListMerger.MY_PROXIES;
            if (ProxyListsStore.membership(id, target) == null) {
                ProxyListsStore.addMembership(id, target);
                ProxyListsStore.save();
                if (!ListMerger.MY_PROXIES.equals(target)) {
                    notifyUpdated(target);
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    /** LaunchActivity.onResume(): refreshes happen only in the foreground (§5.1). */
    public void onAppResumed() {
        try {
            resumed = true;
            ProxyCheckScheduler.getInstance().onAppResumed(); // the proxy in use gets its time to connect (R200)
            checkDue();
            ProxyCuratorVerifier.getInstance().checkDue(); // M5: curators once a day (§7.2)
            ProxyRotationController.onAppResumed(); // auto-switch looks only at a proxy that is down in front of the user (R194)
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public void onAppPaused() {
        resumed = false;
        AndroidUtilities.cancelRunOnUIThread(dueCheck);
    }

    // ------------------------------------------------------------------ schedule

    private void checkDue() {
        AndroidUtilities.cancelRunOnUIThread(dueCheck);
        if (!resumed) {
            return;
        }
        final long now = System.currentTimeMillis();
        long next = Long.MAX_VALUE;
        for (ListsState.ListInfo l : new ArrayList<>(ProxyListsStore.get().lists)) {
            if (!"url".equals(l.sourceType) || !l.autoUpdate) {
                continue; // R140: the user turned automatic updates off for this list (Update Now still works)
            }
            final int minutes = intervalMinutes(l);
            if (FetchPolicy.isDueMinutes(now, l.lastUpdatedAt, l.lastAttemptAt, l.failStreak, minutes, l.retryNotBefore)) {
                updateList(l.id, false);
            } else {
                next = Math.min(next, FetchPolicy.nextDueAtMinutes(l.lastUpdatedAt, l.lastAttemptAt, l.failStreak, minutes, l.retryNotBefore));
            }
        }
        if (next != Long.MAX_VALUE) {
            final long delay = Math.max(60_000L, Math.min(6 * 3_600_000L, next - now));
            AndroidUtilities.runOnUIThread(dueCheck, delay);
        }
    }

    /** A list that auto-switch uses updates itself, so it can bring proxies when there is none to switch to (R195). */
    public static boolean mayBringProxies() {
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (l.autoSwitch && l.autoUpdate && "url".equals(l.sourceType)) {
                return true;
            }
        }
        return false;
    }

    /**
     * SPEC §5.1 (REVIEW R195): nothing answers. Where proxies get blocked, a whole list can be dead hours before its next
     * update, while its source has new ones: the lists are updated now.
     * @param autoSwitch the proxy in use has failed, and none of auto-switch's candidates takes its place: the lists it
     *                   uses; false: the proxy screen's checks fail, and it shows every list
     */
    public void onNothingAnswers(boolean autoSwitch) {
        for (ListsState.ListInfo l : new ArrayList<>(ProxyListsStore.get().lists)) {
            if (l.autoSwitch || !autoSwitch) {
                updateEarly(l.id);
            }
        }
    }

    /**
     * None of this list's proxies answers: it is updated before its time, though not more often than
     * FetchPolicy.isEarlyDue says, and only in the foreground, as every automatic update. The network itself may be down,
     * so a failure is not shown on the card, and the updates on time keep their own schedule.
     */
    public void updateEarly(String listId) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (!resumed || l == null || !l.autoUpdate || !"url".equals(l.sourceType) || updating.containsKey(listId)) {
            return;
        }
        final long elapsed = SystemClock.elapsedRealtime();
        final Long last = lastEarlyUpdate.get(listId);
        if (last != null && elapsed - last < FetchPolicy.EARLY_RETRY_MS
                || !FetchPolicy.isEarlyDue(System.currentTimeMillis(), l.lastUpdatedAt, l.lastAttemptAt, l.retryNotBefore)) {
            return;
        }
        lastEarlyUpdate.put(listId, elapsed);
        FileLog.d("proxy lists: nothing answers: a list is updated before its time");
        startUpdate(l, false, true, null);
    }

    /** How often a list updates itself, in minutes: the user's choice, else the list's own, else 6 hours (R140). */
    public static int intervalMinutes(ListsState.ListInfo l) {
        return FetchPolicy.intervalMinutes(l.updateIntervalMinutes, l.updateIntervalHours, l.metaUpdateIntervalHours);
    }

    // ------------------------------------------------------------------ add, update, remove

    public static String listIdentity(ListsState.ListInfo l) {
        if ("url".equals(l.sourceType)) {
            return ProxyListLink.normalizeUrl(l.sourceValue);
        } else if ("channel".equals(l.sourceType)) {
            return "channel:" + l.sourceValue.toLowerCase(Locale.ROOT);
        } else if ("invite".equals(l.sourceType)) {
            return "invite:" + l.sourceValue;
        }
        return l.id;
    }

    public static ListsState.ListInfo findList(ProxyListLink link) {
        final String identity = link.identity();
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (identity != null && identity.equals(listIdentity(l))) {
                return l;
            }
        }
        return null;
    }

    private static int countLists() {
        int n = 0;
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (!ListMerger.MY_PROXIES.equals(l.id)) {
                n++;
            }
        }
        return n;
    }

    /**
     * Adds a URL list (UI thread). Channel and invite sources come in a later milestone.
     * The callback runs exactly once, unless the returned canceller runs first; list == null with existed == true
     * means an earlier call for the same link is still in progress.
     * @return a canceller while the download runs (it stops, and its late result is dropped), or null if nothing started
     */
    public Runnable addList(ProxyListLink link, AddCallback callback) {
        final ListsState.ListInfo existing = findList(link);
        if (existing != null) {
            callback.onResult(existing, true, null, ProxyListsStore.membersOf(existing.id).size());
            return null;
        }
        if (countLists() >= Limits.MAX_LISTS) {
            callback.onResult(null, false, Problem.of(FetchPolicy.Failure.LIST_CAP), 0);
            return null;
        }
        final String identity = link.identity();
        if (!adding.add(identity)) {
            callback.onResult(null, true, null, 0); // the same link tapped twice: the first attempt reports
            return null;
        }
        final ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "l" + UUID.randomUUID().toString().replace("-", "");
        l.title = link.name;
        l.sourceType = "url";
        l.sourceValue = link.value;
        fetch(l, false, true, result -> {
            adding.remove(identity);
            finishAdd(link, l, result, callback);
        });
        return () -> {
            nextGeneration(l.id); // the download is stopped, and its result dropped (R182)
            adding.remove(identity);
        };
    }

    /** The second half of adding: the downloaded list is checked against the limits and applied (UI thread). */
    private void finishAdd(ProxyListLink link, ListsState.ListInfo l, FetchResult result, AddCallback callback) {
        final ListsState.ListInfo raced = findList(link);
        if (raced != null) {
            callback.onResult(raced, true, null, ProxyListsStore.membersOf(raced.id).size());
            return;
        }
        if (result.failure != null) {
            callback.onResult(null, false, result.problem(), 0);
            return;
        }
        if (result.ids.isEmpty()) {
            callback.onResult(null, false, Problem.of(FetchPolicy.Failure.NOT_A_LIST), 0);
            return;
        }
        if (countLists() >= Limits.MAX_LISTS) {
            callback.onResult(null, false, Problem.of(FetchPolicy.Failure.LIST_CAP), 0);
            return;
        }
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        int newProxies = 0;
        for (String id : result.ids) {
            if (!byId.containsKey(id)) {
                newProxies++;
            }
        }
        if (SharedConfig.proxyList.size() + newProxies > Limits.MAX_TOTAL_PROXIES) {
            callback.onResult(null, false, Problem.of(FetchPolicy.Failure.PROXY_CAP), 0); // §5.2: refused, with the reason
            return;
        }
        ProxyListsStore.get().lists.add(l);
        l.lastAttemptAt = System.currentTimeMillis();
        apply(l, result, result.ids, false);
        callback.onResult(l, false, null, ProxyListsStore.membersOf(l.id).size());
        checkDue(); // its next refresh is planned like the others'
    }

    /** A downloaded list before it is added (PLAN §3.4): nothing is added, and no proxy is checked, until Add. */
    public static final class Preview {
        public final ProxyListLink link;
        final ListsState.ListInfo list;
        final FetchResult result;

        Preview(ProxyListLink link, ListsState.ListInfo list, FetchResult result) {
            this.link = link;
            this.list = list;
            this.result = result;
        }

        /** The link's name, else the list's own title, else its host. */
        public String title() {
            if (!TextUtils.isEmpty(link.name)) {
                return link.name;
            }
            if (result.document != null && !TextUtils.isEmpty(result.document.meta.title)) {
                return result.document.meta.title;
            }
            return hostOf(link.value);
        }

        public String host() {
            return hostOf(link.value);
        }

        /** The channel the list names (profile-channel), as the list will keep it; null if it names none (§5.1). */
        public String declaredChannel() {
            return result.document != null && !result.viaMirror ? result.document.meta.channel : null;
        }

        public int count() {
            return result.ids.size();
        }

        /** The first proxies, as the list names them, or their addresses. */
        public List<String> sample(int max) {
            final List<String> out = new ArrayList<>();
            for (String id : result.ids) {
                if (out.size() >= max) {
                    break;
                }
                final ListDocument.Entry entry = result.entries.get(id);
                final ProxySettings settings = result.settings.get(id);
                if (entry != null && !TextUtils.isEmpty(entry.link.name)) {
                    out.add(entry.link.name);
                } else if (settings != null) {
                    out.add(settings.getType() == ProxySettings.Type.WEB ? settings.getAddress() : settings.getAddress() + ":" + settings.getPort());
                }
            }
            return out;
        }
    }

    public interface PreviewCallback {
        /** Exactly one of preview (ready to add), existing (already added) and problem is set. */
        void onResult(Preview preview, ListsState.ListInfo existing, Problem problem);
    }

    /** Downloads a list for the add sheet without adding it (UI thread). @return a canceller, or null if done at once */
    public Runnable preview(ProxyListLink link, PreviewCallback callback) {
        final ListsState.ListInfo existing = findList(link);
        if (existing != null) {
            callback.onResult(null, existing, null);
            return null;
        }
        if (countLists() >= Limits.MAX_LISTS) {
            callback.onResult(null, null, Problem.of(FetchPolicy.Failure.LIST_CAP));
            return null;
        }
        final ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "l" + UUID.randomUUID().toString().replace("-", "");
        l.title = link.name;
        l.sourceType = "url";
        l.sourceValue = link.value;
        fetch(l, false, true, result -> {
            if (result.failure != null) {
                callback.onResult(null, null, result.problem());
            } else if (result.ids.isEmpty()) {
                callback.onResult(null, null, Problem.of(FetchPolicy.Failure.NOT_A_LIST));
            } else {
                callback.onResult(new Preview(link, l, result), null, null);
            }
        });
        return () -> nextGeneration(l.id);
    }

    /** Adds a list the user saw in the add sheet, from that same download (UI thread). */
    public void addPreviewed(Preview preview, AddCallback callback) {
        addPreviewed(preview, null, callback);
    }

    /**
     * The same, from a Proxy List card (M5, SPEC §12.3): poster is the channel that posted it, or null. Its username
     * is kept before the list's first update, so the curator check after that update can verify the list by its post.
     */
    public void addPreviewed(Preview preview, ProxyListCard.Poster poster, AddCallback callback) {
        if (poster != null) {
            preview.list.curatorPostedBy = poster.evidenceFor(preview.declaredChannel());
        }
        finishAdd(preview.link, preview.list, preview.result, (list, existed, problem, proxies) -> {
            if (existed && list != null) {
                notePostedBy(list.id, poster); // added meanwhile (another tap): the evidence still counts
            }
            callback.onResult(list, existed, problem, proxies);
        });
    }

    /**
     * SPEC §12.3: a card for a list the user has was tapped, and this channel posted it. Its evidence is kept and,
     * when new, the curator is checked at once (CuratorCheck.notePostedBy).
     */
    public void notePostedBy(String listId, ProxyListCard.Poster poster) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || poster == null) {
            return;
        }
        if (CuratorCheck.notePostedBy(l, poster.evidenceFor(l.providerChannel))) {
            ProxyListsStore.save();
            ProxyCuratorVerifier.getInstance().checkIfDue(listId);
        }
    }

    /** Refreshes one URL list (UI thread). A manual "Update now" is debounced (§5.1). */
    public boolean updateList(String listId, boolean manual) {
        return updateList(listId, manual, null);
    }

    /**
     * A manual update takes the place of a background one that is running (REVIEW R196). On a blocked network that one may
     * take two minutes, and more behind other lists: the user was told that an update runs already, and then nothing.
     * @return false if nothing was started (not a URL list, already updating, or a manual update within 10 s);
     * otherwise the callback, if any, runs once with the result unless the list is removed meanwhile
     */
    public boolean updateList(String listId, boolean manual, UpdateCallback callback) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || !"url".equals(l.sourceType) || (manual ? isUserUpdating(listId) : updating.containsKey(listId))) {
            return false;
        }
        final long now = System.currentTimeMillis();
        if (manual) {
            final Long last = lastManualUpdate.get(listId);
            if (last != null && now - last >= 0 && now - last < FetchPolicy.MANUAL_UPDATE_DEBOUNCE_MS) {
                return false;
            }
            lastManualUpdate.put(listId, now);
        }
        l.lastAttemptAt = now;
        startUpdate(l, manual, false, callback);
        return true;
    }

    /** @param early before its time (R195): if it fails, nothing is noted */
    private void startUpdate(ListsState.ListInfo l, boolean manual, boolean early, UpdateCallback callback) {
        final String listId = l.id;
        updating.put(listId, manual);
        fetch(l, true, manual, result -> { // a running download of the list is stopped
            updating.remove(listId);
            final ListsState.ListInfo current = ProxyListsStore.get().list(listId);
            if (current != l) {
                return; // removed while fetching
            }
            if (result.notModified) {
                l.lastUpdatedAt = System.currentTimeMillis();
                l.failStreak = 0;
                l.lastError = null;
                l.retryNotBefore = 0;
                ProxyListsStore.save();
                notifyUpdated(listId);
                if (callback != null) {
                    callback.onResult(l, null, true);
                }
                checkDue();
                return;
            }
            if (result.failure == null && result.ids.isEmpty()) {
                result.failure = FetchPolicy.Failure.NOT_A_LIST;
            }
            if (result.failure != null) {
                final Problem problem = result.problem();
                if (!early) {
                    l.failStreak++;
                    l.lastError = problem.code();
                }
                // GitHub asks clients not to come back before the time it gives (Retry-After); background refreshes obey.
                l.retryNotBefore = result.retryAfterMs > 0 ? System.currentTimeMillis() + result.retryAfterMs : 0;
                ProxyListsStore.save(); // nothing else changes (§5.3: a bad response changes nothing)
                notifyUpdated(listId);
                if (callback != null) {
                    callback.onResult(l, problem, false);
                }
                checkDue(); // the retry after the backoff, also while the app stays open
                return;
            }
            // Round 12: the proxies the user deleted from this list stay out.
            final List<String> ids = ListMerger.withoutDeleted(result.ids, l.deleted);
            // §5.2: new proxies only while the total stays within the cap. The proxies this update deletes make room
            // first (REVIEW R133: before, a list at the cap kept its old proxies for good and still said "updated").
            final ListMerger.Plan whole = ListMerger.planIds(l.id, ProxyListsStore.membersOf(l.id), ids,
                    ProxyListsStore.listsOfProxy(), ProxyListsStore.pinned(), currentProxyId());
            final ListMerger.Capped capped = ListMerger.capNew(ids, ProxyListsStore.proxiesById().keySet(),
                    SharedConfig.proxyList.size(), whole.delete.size(), Limits.MAX_TOTAL_PROXIES);
            if (capped.skipped > 0) {
                // Not stored as "seen": otherwise a 304 would keep the skipped entries out after space is freed.
                result.etag = null;
                result.lastModified = null;
                FileLog.d("proxy lists: the proxy limit was reached, " + capped.skipped + " new proxies not added");
            }
            apply(l, result, capped.fresh, capped.skipped > 0);
            if (callback != null) {
                callback.onResult(l, null, false);
            }
            checkDue();
        });
    }

    /** True while the list is being downloaded (its card says so). */
    public boolean isUpdating(String listId) {
        return listId != null && updating.containsKey(listId);
    }

    /** True while an update that the user asked for runs: until its result comes, another one makes no sense. */
    public boolean isUserUpdating(String listId) {
        return Boolean.TRUE.equals(updating.get(listId));
    }

    /** Removes a list (UI thread). Proxies in other lists stay; pinned and current ones move to My Proxies. */
    public void removeList(String listId) {
        if (ListMerger.MY_PROXIES.equals(listId)) {
            return;
        }
        final ListsState s = ProxyListsStore.get();
        final ListsState.ListInfo l = s.list(listId);
        if (l == null) {
            return;
        }
        nextGeneration(listId);
        final ListMerger.Plan plan = ListMerger.planRemoval(listId, ProxyListsStore.membersOf(listId),
                ProxyListsStore.listsOfProxy(), ProxyListsStore.pinned(), currentProxyId());
        applyDrops(listId, plan);
        s.lists.remove(l);
        SharedConfig.saveProxyList(); // writes "proxy_list" and our state together
        notifyUpdated(listId);
    }

    // ------------------------------------------------------------------ fetch (background) and merge (UI)

    private int nextGeneration(String listId) {
        final Integer g = generations.get(listId);
        final int next = g == null ? 1 : g + 1;
        generations.put(listId, next);
        // Its running download is stale now: stopped, not only dropped (REVIEW R182: a closed sheet's download went on
        // for minutes on a slow link).
        final ListFetcher.Cancel running = downloads.remove(listId);
        if (running != null) {
            running.cancel();
        }
        return next;
    }

    /**
     * @param userInitiated Add and "Update now": the user waits, so network errors and 5xx get up to two quick
     *                      retries (FetchPolicy.quickRetryDelayMs). Background refreshes back off instead (§5.1).
     */
    private void fetch(ListsState.ListInfo l, boolean conditional, boolean userInitiated, FetchDone done) {
        final int generation = nextGeneration(l.id);
        final String listId = l.id;
        final String url = l.sourceValue;
        final String etag = conditional ? l.etag : null;
        final String lastModified = conditional ? l.lastModified : null;
        final boolean personal = l.personal;
        final List<String> mirrors = new ArrayList<>(l.mirrors);
        final String lastPrimaryChannel = l.providerChannel;
        final ListFetcher.Cancel cancel = new ListFetcher.Cancel();
        downloads.put(listId, cancel);
        run(() -> {
            final FetchResult result = fetchBlocking(url, etag, lastModified, personal, mirrors, lastPrimaryChannel, userInitiated, cancel);
            AndroidUtilities.runOnUIThread(() -> {
                if (downloads.get(listId) == cancel) {
                    downloads.remove(listId);
                }
                if (result.cameQuickly) {
                    ProxyCheckScheduler.getInstance().linkIsQuick(); // before the list's proxies are checked
                }
                final Integer g = generations.get(listId);
                if (g == null || g != generation) {
                    // Superseded or removed: a stale result is dropped (§5.3). A newer download of the list keeps its
                    // "Updating" mark (REVIEW R187): without it the card stopped saying so, and the schedule started a
                    // background download over the one the user waits for.
                    if (!downloads.containsKey(listId)) {
                        updating.remove(listId);
                    }
                    return;
                }
                done.run(result);
            });
        }, userInitiated);
    }

    private static FetchResult fetchBlocking(String url, String etag, String lastModified, boolean personal,
                                             List<String> mirrors, String lastPrimaryChannel, boolean userInitiated,
                                             ListFetcher.Cancel cancel) {
        // A user-started download's attempts and the waits between them share one minute (REVIEW R183: three attempts
        // of a minute each kept a sheet on a throttled link loading for three). A background one makes one attempt.
        final long started = System.nanoTime();
        FetchResult r = null;
        for (int retries = 0; ; retries++) {
            final long limit = r == null ? FetchPolicy.TOTAL_TIMEOUT_MS : FetchPolicy.attemptLimitMs(sinceMs(started));
            if (limit < 0) {
                break; // the minute was used up meanwhile: the last attempt's failure stands
            }
            r = fetchOnce(url, etag, lastModified, personal, cancel, limit);
            r.attempts = retries + 1;
            if (r.failure == null || !userInitiated || cancel.isCancelled()) {
                break;
            }
            final long wait = FetchPolicy.quickRetryDelayMs(retries, r.failure, r.networkKind, r.httpCode, r.retryAfterMs);
            if (wait < 0 || FetchPolicy.attemptLimitMs(sinceMs(started) + wait) < 0 || !pause(wait, cancel)) {
                break;
            }
        }
        if (r.failure != null && r.attempts > 1) {
            FileLog.d("proxy lists: gave up after " + r.attempts + " attempts");
        }
        if (r.failure != null && !cancel.isCancelled() && FetchPolicy.mayTryMirror(personal, r.httpCode, mirrors.size())) {
            // The mirrors share one more minute, as the primary's attempts do (REVIEW R183): with a minute each, a list
            // with three mirrors kept a throttled download going for four.
            final long mirrorsStarted = System.nanoTime();
            for (String mirror : mirrors) {
                final long limit = FetchPolicy.attemptLimitMs(sinceMs(mirrorsStarted));
                if (cancel.isCancelled() || limit < 0) {
                    break;
                }
                try {
                    final ListFetcher.Response response = ListFetcher.get(mirror, null, null, cancel, limit);
                    if (response.code != 200) {
                        continue;
                    }
                    final ListDocument document = ListDocumentParser.parse(response.body, response.headers);
                    if (!document.isUsable() || !FetchPolicy.mirrorContentAccepted(lastPrimaryChannel, document.meta.channel)) {
                        continue;
                    }
                    final FetchResult m = new FetchResult();
                    m.httpCode = 200;
                    m.document = document;
                    m.viaMirror = true;
                    m.attempts = r.attempts;
                    convert(m);
                    return m;
                } catch (Exception ignore) {
                    // try the next mirror
                }
            }
        }
        return r;
    }

    private static long sinceMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /**
     * Waits between quick retries; false when the download was cancelled meanwhile. A real wait on a download thread:
     * timed by System.nanoTime(), as the download's own limit is, not by the app's clock.
     */
    private static boolean pause(long ms, ListFetcher.Cancel cancel) {
        final long end = System.nanoTime() + ms * 1_000_000L;
        try {
            while (!cancel.isCancelled()) {
                final long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    return true;
                }
                Thread.sleep(Math.min(left, 250));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** One GET. Failures keep what the message and the log need: the kind of network error, the status, Retry-After. */
    private static FetchResult fetchOnce(String url, String etag, String lastModified, boolean personal,
                                         ListFetcher.Cancel cancel, long limitMs) {
        final FetchResult r = new FetchResult();
        try {
            final long asked = System.nanoTime();
            final ListFetcher.Response response = ListFetcher.get(url, etag, lastModified, cancel, limitMs);
            r.cameQuickly = FetchPolicy.cameQuickly(response.code, response.body == null ? 0 : response.body.length, sinceMs(asked));
            r.httpCode = response.code;
            if (response.code == 304) {
                r.notModified = true;
                return r;
            }
            if (response.code == 200) {
                final ListDocument document = ListDocumentParser.parse(response.body, response.headers);
                if (!document.isUsable()) {
                    r.failure = FetchPolicy.Failure.NOT_A_LIST;
                    return r;
                }
                r.document = document;
                r.etag = response.etag;
                r.lastModified = response.lastModified;
                convert(r);
                return r;
            }
            r.failure = FetchPolicy.failureForHttp(response.code, personal);
            r.retryAfterMs = FetchPolicy.retryAfterMs(response.retryAfter, System.currentTimeMillis());
            FileLog.d("proxy lists: " + hostOf(url) + " answered HTTP " + response.code
                    + (r.retryAfterMs >= 0 ? ", Retry-After " + r.retryAfterMs + " ms" : ""));
        } catch (ListDocumentParser.TooLargeException e) {
            r.failure = FetchPolicy.Failure.TOO_LARGE;
        } catch (IOException e) {
            r.failure = FetchPolicy.Failure.NETWORK;
            r.networkKind = FetchPolicy.classify(e);
            if (cancel.isCancelled()) {
                return r; // stopped on purpose (R182): its result is dropped
            }
            // The evidence for "why": the exception class always; its message only for lists that are not personal,
            // so a member's token can never end up in a log.
            FileLog.e("proxy lists: " + hostOf(url) + " failed, " + r.networkKind + ": " + e.getClass().getName()
                    + (personal ? "" : ": " + e.getMessage()));
        } catch (RuntimeException e) {
            FileLog.e(e);
            r.failure = FetchPolicy.Failure.NETWORK;
            r.networkKind = FetchPolicy.NetworkKind.OTHER;
        }
        return r;
    }

    /** Each entry becomes the app's own ProxySettings exactly as if its link were tapped (SPEC §5.2). */
    private static void convert(FetchResult r) {
        for (ListDocument.Entry e : r.document.entries) {
            final ProxySettings settings = ProxySettings.fromUri(Uri.parse(e.link.settingsLink()));
            if (settings == null || !settings.isValid()) {
                continue;
            }
            final String id = ProxyListsStore.identity(settings);
            if (r.settings.containsKey(id)) {
                continue; // two spellings of one proxy: the first one wins, like duplicates in the source
            }
            r.ids.add(id);
            r.settings.put(id, settings);
            r.entries.put(id, e);
        }
    }

    /**
     * SPEC §5.4, §5.5: the failover pool and its order, in batches: the first 8, then the rest (UI thread).
     * The pool is every list the current proxy belongs to (My Proxies included); if that leaves no other proxy,
     * every proxy, as before this feature. If the pool is smaller than that, the others follow (REVIEW R123): a proxy
     * of My Proxies that fails, with My Proxies failing too, must not lock the user out while the lists hold working
     * proxies. Their best 8 come right after the pool's best 8, before the rest of the pool (R202): where a list of a
     * hundred was blocked as a whole, two minutes went by before another list's turn came. WEB proxies are left out
     * while the app is in the background.
     */
    public static List<List<SharedConfig.ProxyInfo>> failoverBatches() {
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        final String currentId = currentProxyId();
        final Set<String> excluded = excludedFromAutoSwitch(); // R140: lists with "Use for auto-switch" off
        final Set<String> pool = new LinkedHashSet<>();
        if (currentId != null) {
            for (ListsState.Membership m : new ArrayList<>(ProxyListsStore.get().memberships)) {
                if (m.proxyId.equals(currentId)) {
                    pool.addAll(ProxyListsStore.membersOf(m.listId));
                }
            }
        }
        pool.remove(currentId);
        pool.retainAll(byId.keySet());
        pool.removeAll(excluded);
        if (pool.isEmpty()) {
            pool.addAll(byId.keySet());
            pool.remove(currentId);
            pool.removeAll(excluded);
        }
        final Set<String> others = new LinkedHashSet<>(byId.keySet());
        others.removeAll(pool);
        others.remove(currentId);
        others.removeAll(excluded);
        final List<List<SharedConfig.ProxyInfo>> batches = batchesOf(pool, byId, currentId);
        final List<List<SharedConfig.ProxyInfo>> theirs = batchesOf(others, byId, currentId);
        if (batches.size() > 1 && !theirs.isEmpty()) {
            batches.add(1, theirs.remove(0));
        }
        batches.addAll(theirs);
        return batches;
    }

    /**
     * R140: the proxies auto-switch leaves alone: those only in lists whose "Use for auto-switch" is off. A proxy also in
     * My Proxies or in another list that allows it stays a candidate.
     */
    static Set<String> excludedFromAutoSwitch() {
        final ListsState s = ProxyListsStore.get();
        final Set<String> offLists = new HashSet<>();
        for (ListsState.ListInfo l : s.lists) {
            if (!l.autoSwitch && !ListMerger.MY_PROXIES.equals(l.id)) {
                offLists.add(l.id);
            }
        }
        if (offLists.isEmpty()) {
            return new HashSet<>();
        }
        final Set<String> off = new HashSet<>();
        final Set<String> on = new HashSet<>();
        for (ListsState.Membership m : s.memberships) {
            (offLists.contains(m.listId) ? off : on).add(m.proxyId);
        }
        off.removeAll(on);
        return off;
    }

    // ------------------------------------------------------------------ the fastest (R142)

    private static final String KEY_SWITCH_FASTEST = "proxy_lists_switch_fastest";
    /** "Clearly faster": at most 70% of the current proxy's time, and at least 50 ms less. */
    private static final double FASTER_RATIO = 0.7;
    private static final long FASTER_ABS_MS = 50;

    /** "Switch to the fastest", under Auto-switch: off unless the user turns it on. */
    public static boolean isSwitchToFastest() {
        return MessagesController.getGlobalMainSettings().getBoolean(KEY_SWITCH_FASTEST, false);
    }

    public static void setSwitchToFastest(boolean on) {
        MessagesController.getGlobalMainSettings().edit().putBoolean(KEY_SWITCH_FASTEST, on).apply();
    }

    /** "Clearly faster" (R142): at most 70% of the other's time, and at least 50 ms less. */
    public static boolean isClearlyFaster(long candidateMs, long currentMs) {
        return candidateMs > 0 && currentMs > 0 && candidateMs <= currentMs * FASTER_RATIO && currentMs - candidateMs >= FASTER_ABS_MS;
    }

    /**
     * R142, "Switch to the fastest": a proxy clearly faster than the one in use, from the latest results of both (each
     * younger than 15 minutes, the screens' own reuse), among the proxies auto-switch may use. Round 12: this only
     * picks a candidate; ProxyRotationController checks both again before it switches. Candidates whose check again
     * did not confirm it (rejected, elapsed time) are left alone for rejectMs. Null if there is none, or the proxy in
     * use has no recent answer to compare with.
     */
    public static SharedConfig.ProxyInfo clearlyFaster(SharedConfig.ProxyInfo current, Map<String, Long> rejected, long nowElapsed, long rejectMs) {
        if (current == null) {
            return null;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        final long currentMs = scheduler.latestLatency(current, CheckQueue.STALE_MS);
        if (currentMs <= 0) {
            return null;
        }
        final Set<String> excluded = excludedFromAutoSwitch();
        SharedConfig.ProxyInfo best = null;
        long bestMs = Long.MAX_VALUE;
        for (Map.Entry<String, SharedConfig.ProxyInfo> e : ProxyListsStore.proxiesById().entrySet()) {
            final SharedConfig.ProxyInfo info = e.getValue();
            if (info == current || excluded.contains(e.getKey())) {
                continue;
            }
            final Long rejectedAt = rejected.get(e.getKey());
            if (rejectedAt != null && nowElapsed - rejectedAt < rejectMs) {
                continue;
            }
            final long ms = scheduler.latestLatency(info, CheckQueue.STALE_MS);
            if (ms > 0 && ms < bestMs && !scheduler.isDropping(info)) {
                best = info;
                bestMs = ms;
            }
        }
        return best != null && isClearlyFaster(bestMs, currentMs) ? best : null;
    }

    /** These proxies in the order auto-switch asks them: the first 8, then the rest. */
    private static List<List<SharedConfig.ProxyInfo>> batchesOf(Set<String> ids, Map<String, SharedConfig.ProxyInfo> byId, String currentId) {
        final List<FailoverPlanner.Candidate> candidates = new ArrayList<>(ids.size());
        for (String id : ids) {
            final SharedConfig.ProxyInfo info = byId.get(id);
            final boolean web = info.settings.getType() == ProxySettings.Type.WEB;
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
            if (meta == null || meta.lastCheckAt == 0) {
                // Not checked since this feature: the ping saved with the proxy list is the best that is known.
                final boolean tested = info.ping > 0 || info.availableCheckTime > 0;
                candidates.add(new FailoverPlanner.Candidate(id, web, false, info.ping > 0 ? info.ping : -1, tested, tested && !info.available));
            } else {
                candidates.add(ProxyHealth.candidate(id, web, false, meta));
            }
        }
        final List<String> order = new ArrayList<>(), others = new ArrayList<>(), dropping = new ArrayList<>();
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        for (String id : FailoverPlanner.order(candidates, currentId, ApplicationLoader.mainInterfacePaused)) {
            final int standing = scheduler.standing(byId.get(id));
            (standing > 0 ? dropping : standing < 0 ? order : others).add(id); // those that last first (REVIEW R250)
        }
        order.addAll(others);
        order.addAll(dropping); // they answer, and the connection does not hold (REVIEW R239)
        final List<List<SharedConfig.ProxyInfo>> batches = new ArrayList<>();
        for (List<String> group : ProxyHealth.failoverBatches(order)) {
            final List<SharedConfig.ProxyInfo> batch = new ArrayList<>(group.size());
            for (String id : group) {
                batch.add(byId.get(id));
            }
            batches.add(batch);
        }
        return batches;
    }

    private static String currentProxyId() {
        return SharedConfig.currentProxy != null ? ProxyListsStore.identity(SharedConfig.currentProxy.settings) : null;
    }

    /**
     * Applies a usable document to the proxy collection and saves both keys together (UI thread).
     * @param capReached new entries were left out for the total cap: the list shows it until an update fits
     */
    private void apply(ListsState.ListInfo l, FetchResult r, List<String> fresh, boolean capReached) {
        final ListMerger.Plan plan = ListMerger.planIds(l.id, ProxyListsStore.membersOf(l.id), fresh,
                ProxyListsStore.listsOfProxy(), ProxyListsStore.pinned(), currentProxyId());
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        if (!plan.noop) {
            for (String id : plan.add) {
                if (!byId.containsKey(id)) {
                    final SharedConfig.ProxyInfo info = new SharedConfig.ProxyInfo(r.settings.get(id));
                    SharedConfig.proxyList.add(info);
                    byId.put(id, info);
                }
                fillMembership(ProxyListsStore.addMembership(id, l.id), r.entries.get(id));
            }
            for (String id : plan.keep) {
                fillMembership(ProxyListsStore.addMembership(id, l.id), r.entries.get(id));
            }
            for (String id : plan.add) {
                cameBack(id);
            }
            for (String id : plan.keep) {
                cameBack(id);
            }
            for (String id : plan.keepPinned) {
                // Round 12: pinned, so it stays in this list, though the list no longer has it.
                ProxyListsStore.meta(id, true).removedFromList = true;
            }
            applyDrops(l.id, plan);
        }
        final ListDocument.Meta meta = r.document.meta;
        l.providerTitle = meta.title;
        l.announce = meta.announce;
        l.testedFrom = meta.testedFrom;
        l.reportBot = meta.reportBot;
        l.promoteBot = meta.promoteBot;
        l.supportUrl = meta.supportUrl;
        l.expireAtSec = meta.expireAt != null ? meta.expireAt : 0;
        l.personal = meta.personal;
        if (!r.viaMirror) {
            // Mirrors and the channel are learned only from the primary URL (§5.1).
            l.providerChannel = meta.channel;
            l.mirrors.clear();
            if (!meta.personal) {
                l.mirrors.addAll(meta.mirrors);
            }
            l.etag = r.etag;
            l.lastModified = r.lastModified;
        } else {
            // The list now holds the mirror's copy, which may lag behind the primary (§5.1). The primary's validators
            // describe content the list no longer has: the next update asks the primary without them, or its 304 would
            // keep the copy until the primary changed (REVIEW R185).
            l.etag = null;
            l.lastModified = null;
        }
        l.metaUpdateIntervalHours = meta.updateIntervalHours != null ? meta.updateIntervalHours : 0;
        l.lastUpdatedAt = System.currentTimeMillis();
        l.failStreak = 0;
        l.lastError = capReached ? Problem.of(FetchPolicy.Failure.PROXY_CAP).code() : null;
        l.retryNotBefore = 0;
        SharedConfig.saveProxyList(); // "proxy_list" and "proxy_lists_v1" in one editor
        notifyUpdated(l.id);
        ProxyCuratorVerifier.getInstance().checkIfDue(l.id); // M5: the channel it names (§7.2), when logged in
    }

    /** A proxy the list has (again): no longer "removed from list". */
    private static void cameBack(String id) {
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        if (meta != null && meta.removedFromList) {
            meta.removedFromList = false;
        }
    }

    private static void fillMembership(ListsState.Membership m, ListDocument.Entry e) {
        if (e == null) {
            return;
        }
        m.providerName = e.link.name;
        m.providerChannel = e.link.channel;
        m.country = e.country;
        m.position = e.position;
        if (e.placement != null) {
            m.placementRank = e.placement.rank;
            m.placementFromSec = e.placement.from;
            m.placementUntilSec = e.placement.until;
            m.placementSponsor = e.placement.sponsor;
        } else {
            m.placementRank = 0;
            m.placementFromSec = 0;
            m.placementUntilSec = 0;
            m.placementSponsor = null;
        }
    }

    private static void applyDrops(String listId, ListMerger.Plan plan) {
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        for (String id : plan.drop) {
            ProxyListsStore.removeMembership(id, listId);
        }
        for (String id : plan.delete) {
            final SharedConfig.ProxyInfo info = byId.get(id);
            if (info != null && info != SharedConfig.currentProxy) {
                SharedConfig.proxyList.remove(info);
            }
            ProxyListsStore.get().proxies.remove(id);
        }
        for (String id : plan.moveToMyProxies) {
            ProxyListsStore.addMembership(id, ListMerger.MY_PROXIES);
            ProxyListsStore.meta(id, true).removedFromList = true;
        }
    }

    private static void notifyUpdated(String listId) {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyListsUpdated, listId);
    }

    // ------------------------------------------------------------------ texts

    /** Whether there is a list besides My Proxies (the proxy screen then shows sections, PLAN §3.2). */
    public static boolean hasSourceLists() {
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (!ListMerger.MY_PROXIES.equals(l.id)) {
                return true;
            }
        }
        return false;
    }

    /** The name a list gives this proxy (its `name`, sanitized when parsed), or null. */
    public static String nameIn(SharedConfig.ProxyInfo info, String listId) {
        final ListsState.Membership m = ProxyListsStore.membership(ProxyListsStore.identity(info.settings), listId);
        return m != null && !TextUtils.isEmpty(m.providerName) ? m.providerName : null;
    }

    /** The name to show for a proxy: the user's own (Rename), else the list's, else null (its address is shown). */
    public static String displayName(SharedConfig.ProxyInfo info, String listId) {
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
        if (meta != null && !TextUtils.isEmpty(meta.customName)) {
            return meta.customName;
        }
        return listId != null ? nameIn(info, listId) : null;
    }

    public static boolean isPinned(SharedConfig.ProxyInfo info) {
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
        return meta != null && meta.pinned;
    }

    /** Pin (PLAN §3.6): a pinned proxy is kept when its list drops it (ListMerger) and never "removed as unavailable". */
    public static void setPinned(SharedConfig.ProxyInfo info, boolean pinned) {
        ProxyListsStore.meta(ProxyListsStore.identity(info.settings), true).pinned = pinned;
        ProxyListsStore.save();
        notifyUpdated(null);
    }

    /** Rename (PLAN §3.6): the user's own name, sanitized like the names lists give (§2); empty clears it. */
    public static void rename(SharedConfig.ProxyInfo info, String name) {
        final String clean = name == null ? null : NameSanitizer.sanitize(name, Limits.MAX_NAME_CODE_POINTS);
        ProxyListsStore.meta(ProxyListsStore.identity(info.settings), true).customName = TextUtils.isEmpty(clean) ? null : clean;
        ProxyListsStore.save();
        notifyUpdated(null);
    }

    /** H1: a proxy added from a link with a `name` keeps it, unless the user already named the proxy. */
    public static void nameFromLink(SharedConfig.ProxyInfo info, String name) {
        if (info == null || TextUtils.isEmpty(name)) {
            return;
        }
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), true);
        if (TextUtils.isEmpty(meta.customName)) {
            meta.customName = name; // already sanitized by the link parser
            ProxyListsStore.save();
            notifyUpdated(null);
        }
    }

    /**
     * The proxy's link with its name (SPEC §2: the `name` query parameter), for Share and Copy. Encoded as SPEC §2 rule
     * 1 says (QueryParams.encode): Uri.encode keeps ' ( ) ! * as they are, which end a pasted link or are dropped from
     * the end of a link Telegram finds in a message (REVIEW R178).
     */
    public static String linkWithName(SharedConfig.ProxyInfo info, String name) {
        final String link = info.settings.getLink();
        return TextUtils.isEmpty(name) ? link : link + (link.indexOf('?') >= 0 ? "&" : "?") + "name=" + QueryParams.encode(name);
    }

    /** SPEC §5.7: only an open list with a public URL is shared by reference; never a personal or private one. */
    public static boolean canShareListReference(ListsState.ListInfo l) {
        if (l == null || !"url".equals(l.sourceType) || TextUtils.isEmpty(l.sourceValue)) {
            return false;
        }
        try {
            return MembershipGate.mayShareListReference(MembershipGate.Gate.valueOf(l.gate), l.personal);
        } catch (IllegalArgumentException e) {
            return false; // a gate this version doesn't know: not shared
        }
    }

    /**
     * M5 (SPEC §2, §5.7, §7.3): a proxy's link as shared from a list's tab. Its name, and the list's own address
     * (`list=`) when the list may be shared by reference, so the one who gets it can add the whole list; `channel=` only
     * when the list's curator is verified (a claim otherwise, which a link must not spread). name and channel come last
     * (SPEC §2, sender rule 2). From My Proxies (listId null or "my"): the name only, as before.
     */
    public static String shareLink(SharedConfig.ProxyInfo info, String listId) {
        final ListsState.ListInfo l = listId == null || ListMerger.MY_PROXIES.equals(listId) ? null : ProxyListsStore.get().list(listId);
        final StringBuilder b = new StringBuilder(info.settings.getLink());
        String channel = null;
        if (canShareListReference(l)) {
            b.append(b.indexOf("?") >= 0 ? '&' : '?').append("list=").append(QueryParams.encode(l.sourceValue));
            if (CuratorCheck.shown(l) == CuratorCheck.Shown.VERIFIED) {
                channel = l.providerChannel;
            }
        }
        final String name = displayName(info, listId);
        if (!TextUtils.isEmpty(name)) {
            b.append(b.indexOf("?") >= 0 ? '&' : '?').append("name=").append(QueryParams.encode(name)); // R178
        }
        if (channel != null) {
            b.append('&').append("channel=").append(channel);
        }
        return b.toString();
    }

    /**
     * The list's own link, for Share List Link (SPEC §3, REVIEW R177): Telegram's proxy link that starts with the list,
     * then its title, then one of its proxies, https://t.me/proxy?list=…&name=…&server=…&port=…&secret=…. Clients
     * without lists open that proxy; without it they would open t.me/proxy as the username "proxy", a person's. With no
     * proxy to carry, the link is tg://proxy?list=…&name=…, which no client opens as a username. Null if the list may
     * not be shared by its address (§5.7).
     */
    public static String listShareLink(ListsState.ListInfo l) {
        if (!canShareListReference(l)) {
            return null;
        }
        final String title = displayTitle(l);
        final ProxyListLink link = ProxyListLink.ofUrl(l.sourceValue, TextUtils.isEmpty(title) ? null : title);
        return link == null ? null : link.withProxy(proxyToCarry(l.id)).link();
    }

    /**
     * The proxy a list's link carries (R177): the first MTProxy, in the list's own order (the curator's), whose last
     * check answered, so that the link is the same for everyone while that proxy works. Null if none answered.
     */
    static ProxyLink proxyToCarry(String listId) {
        for (SharedConfig.ProxyInfo info : members(listId)) {
            if (info.settings == null || info.settings.getType() != ProxySettings.Type.MTPROTO || !info.available || info.ping <= 0) {
                continue;
            }
            final ProxyLink p = ProxyLink.parse(info.settings.getLink());
            if (p != null && p.type == ProxyLink.Type.MTPROTO && !TextUtils.isEmpty(p.secret)) {
                return p;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ lists of one's own (H8, PLAN §3.6)

    /** A list without a source, filled by hand. Never downloaded (checkDue, updateList: url only). @return null at the limit */
    public static ListsState.ListInfo createManualList(String name) {
        final String clean = name == null ? null : NameSanitizer.sanitize(name, Limits.MAX_NAME_CODE_POINTS);
        if (TextUtils.isEmpty(clean) || countLists() >= Limits.MAX_LISTS) {
            return null;
        }
        final ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "l" + UUID.randomUUID().toString().replace("-", "");
        l.title = clean;
        l.sourceType = "none";
        ProxyListsStore.get().lists.add(l);
        SharedConfig.saveProxyList(); // writes "proxy_list" and the lists state together
        notifyUpdated(l.id);
        return l;
    }

    /**
     * R125: the user's own name for a list (its tab), sanitized like other names (§2). Empty clears it, and the list's
     * name comes back: the one it gives itself, or its host. A list of one's own keeps its name.
     * @return false if the name was refused: empty, for a list of one's own
     */
    public static boolean renameList(String listId, String name) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null) {
            return true; // removed meanwhile: nothing left to name
        }
        final String clean = name == null ? null : NameSanitizer.sanitize(name, Limits.MAX_NAME_CODE_POINTS);
        if (TextUtils.isEmpty(clean) && isManual(l)) {
            return false; // it has no other name to fall back to: refused, and the dialog says so
        }
        l.title = TextUtils.isEmpty(clean) ? null : clean;
        ProxyListsStore.save();
        notifyUpdated(listId);
        return true;
    }

    /** A name for a list of one's own: not empty once cleaned like other names (§2). */
    public static boolean isValidListName(String name) {
        return name != null && !TextUtils.isEmpty(NameSanitizer.sanitize(name, Limits.MAX_NAME_CODE_POINTS));
    }

    // ------------------------------------------------------------------ a list's settings (R140)

    public enum SaveResult { OK, NAME_EMPTY, LINK_INVALID, LINK_IN_USE }

    /**
     * What was typed or pasted as a list's address: a list link as it is, the list of a proxy link that names one, or
     * an address (SPEC §3; ProxyListLink.fromText). Null if none of these.
     */
    public static ProxyListLink parseListLinkText(String text) {
        return ProxyListLink.fromText(text);
    }

    /**
     * Saves a list's settings from its settings screen (UI thread).
     * @param linkText        the list's address. Empty makes the list one of one's own, and it keeps its proxies (and,
     *                        with no name given, the name it shows). A new address is downloaded at once; a list of
     *                        one's own that gets an address keeps the proxies added by hand in My Proxies, because the
     *                        address decides the list's proxies from then on.
     * @param intervalMinutes 0: as the list says (else 6 hours); otherwise at least 15 minutes
     */
    public static SaveResult saveListSettings(String listId, String name, String linkText, boolean autoUpdate,
                                              int intervalMinutes, boolean autoSwitch) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || ListMerger.MY_PROXIES.equals(listId)) {
            return SaveResult.OK;
        }
        String cleanName = name == null ? null : NameSanitizer.sanitize(name, Limits.MAX_NAME_CODE_POINTS);
        final String text = linkText == null ? "" : linkText.trim();
        ProxyListLink link = null;
        if (!text.isEmpty()) {
            link = parseListLinkText(text);
            if (link == null || link.source != ProxyListLink.Source.URL) {
                return SaveResult.LINK_INVALID;
            }
            final ListsState.ListInfo other = findList(link);
            if (other != null && other != l) {
                return SaveResult.LINK_IN_USE;
            }
        }
        if (link == null && TextUtils.isEmpty(cleanName)) {
            cleanName = "url".equals(l.sourceType) ? displayTitle(l) : null; // the name it shows stays
            if (TextUtils.isEmpty(cleanName)) {
                return SaveResult.NAME_EMPTY;
            }
        }
        final boolean wasUrl = "url".equals(l.sourceType);
        final boolean linkChanged = link == null ? wasUrl : !wasUrl || !TextUtils.equals(listIdentity(l), link.identity());
        l.title = TextUtils.isEmpty(cleanName) ? null : cleanName;
        l.autoUpdate = autoUpdate;
        l.updateIntervalMinutes = intervalMinutes <= 0 ? 0 : Math.max(Limits.MIN_UPDATE_MINUTES, Math.min(Limits.MAX_UPDATE_MINUTES, intervalMinutes));
        l.autoSwitch = autoSwitch;
        if (linkChanged) {
            final ProxyListsController c = getInstance();
            c.nextGeneration(listId); // a download from the old address is dropped
            c.updating.remove(listId);
            c.lastManualUpdate.remove(listId);
            if (link == null) {
                l.sourceType = "none";
                l.sourceValue = null;
            } else {
                if (!wasUrl) {
                    for (String id : ProxyListsStore.membersOf(listId)) {
                        ProxyListsStore.addMembership(id, ListMerger.MY_PROXIES); // added by hand: kept
                    }
                }
                l.sourceType = "url";
                l.sourceValue = link.value;
                l.providerTitle = null;
            }
            // What was learned from the old address does not hold for a new one.
            l.etag = null;
            l.lastModified = null;
            l.lastUpdatedAt = 0;
            l.lastAttemptAt = 0;
            l.failStreak = 0;
            l.lastError = null;
            l.retryNotBefore = 0;
            l.mirrors.clear();
            l.providerChannel = null;
            l.personal = false;
        }
        SharedConfig.saveProxyList(); // memberships may have changed
        notifyUpdated(listId);
        if (linkChanged && link != null) {
            getInstance().updateList(listId, true);
        }
        getInstance().checkDue();
        return SaveResult.OK;
    }

    // ------------------------------------------------------------------ adding proxies to a list by hand (R141)

    /** What adding pasted links did. */
    public static final class AddLinksResult {
        public int found;       // proxy links in the text
        public int added;       // now in the list
        public int already;     // were in the list already
        public int skipped;     // a limit, or not a valid proxy
        public boolean limit;   // some were left out for a limit
    }

    /**
     * The proxy links in a pasted text (a list of links, or a message with links in it), added to a list of one's own
     * or to My Proxies. A link's name becomes the proxy's name unless the user named it already. New proxies added to
     * another list stay out of My Proxies.
     */
    public static AddLinksResult addLinks(String listId, String text) {
        final AddLinksResult r = new AddLinksResult();
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        final boolean my = ListMerger.MY_PROXIES.equals(listId);
        if (l == null || !(my || isManual(l))) {
            return r;
        }
        final List<ProxyLink> links = ProxyLink.findAll(text, Limits.MAX_ENTRIES_PER_LIST);
        r.found = links.size();
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        int members = ProxyListsStore.membersOf(listId).size();
        for (ProxyLink link : links) {
            final ProxySettings settings = ProxySettings.fromUri(Uri.parse(link.settingsLink()));
            if (settings == null || !settings.isValid()) {
                r.skipped++;
                continue;
            }
            final String id = ProxyListsStore.identity(settings);
            if (ProxyListsStore.membership(id, listId) != null) {
                r.already++;
                continue;
            }
            if (!my && members >= Limits.MAX_ENTRIES_PER_LIST) {
                r.skipped++;
                r.limit = true;
                continue;
            }
            SharedConfig.ProxyInfo info = byId.get(id);
            if (info == null) {
                if (SharedConfig.proxyList.size() >= Limits.MAX_TOTAL_PROXIES) {
                    r.skipped++;
                    r.limit = true;
                    continue;
                }
                info = new SharedConfig.ProxyInfo(settings);
                SharedConfig.proxyList.add(info);
                byId.put(id, info);
            }
            ProxyListsStore.addMembership(id, listId);
            members++;
            r.added++;
            if (!TextUtils.isEmpty(link.name)) {
                final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, true);
                if (TextUtils.isEmpty(meta.customName)) {
                    meta.customName = link.name; // sanitized by the link parser
                }
            }
        }
        if (r.added > 0) {
            SharedConfig.saveProxyList(); // the new proxies and their list, in one editor
            notifyUpdated(listId);
        }
        return r;
    }

    /** "Enter Manually" from a list's Add Proxy: the list that gets the proxy saved there; null when not open. */
    private static String addTargetListId;

    public static void setAddTarget(String listId) {
        addTargetListId = listId;
    }

    /** SharedConfig.addProxy() added a new proxy: from a list's Add Proxy, it belongs to that list. Never throws. */
    public static void onUserAddedNewProxy(SharedConfig.ProxyInfo info) {
        try {
            final String target = addTargetListId;
            if (target == null || !isManual(ProxyListsStore.get().list(target))) {
                return;
            }
            final String id = ProxyListsStore.identity(info.settings);
            ProxyListsStore.addMembership(id, target);
            ProxyListsStore.removeMembership(id, ListMerger.MY_PROXIES); // saving put it there, having no list then
            ProxyListsStore.save();
            notifyUpdated(target);
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public static boolean isManual(ListsState.ListInfo l) {
        return l != null && "none".equals(l.sourceType) && !ListMerger.MY_PROXIES.equals(l.id);
    }

    /** Lists of one's own, in the order they were made. */
    public static List<ListsState.ListInfo> manualLists() {
        final List<ListsState.ListInfo> out = new ArrayList<>();
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (isManual(l)) {
                out.add(l);
            }
        }
        return out;
    }

    /** Adds proxies to a list of one's own; they stay in their other lists. @return how many were not in it yet */
    public static int addToList(List<SharedConfig.ProxyInfo> infos, String listId) {
        int added = 0;
        for (SharedConfig.ProxyInfo info : infos) {
            final String id = ProxyListsStore.identity(info.settings);
            if (ProxyListsStore.membership(id, listId) == null) {
                ProxyListsStore.addMembership(id, listId);
                added++;
            }
        }
        if (added > 0) {
            SharedConfig.saveProxyList();
            notifyUpdated(listId);
        }
        return added;
    }

    /** Takes a proxy out of a list of one's own; if it is then in no list, it goes back to My Proxies (reconcile). */
    public static void removeFromList(SharedConfig.ProxyInfo info, String listId) {
        ProxyListsStore.removeMembership(ProxyListsStore.identity(info.settings), listId);
        ProxyListsStore.reconcile();
        SharedConfig.saveProxyList();
        notifyUpdated(listId);
    }

    /**
     * Telegram's proxy form has changed this proxy in place, and saves all of them right after this call. For the lists it is
     * another one now. Until REVIEW R228 the user's proxy lost its name, its pin and its place with that, it was gone from My
     * Proxies if a list had the same one, and a list that had the old one as well lost it. Now it stays what it was: in My
     * Proxies, and in the lists of the user's own. A list with a source keeps the old one, as the source has it.
     */
    public static void onProxyEdited(SharedConfig.ProxyInfo info, ProxySettings before) {
        final String was = ProxyListsStore.identity(before), is = ProxyListsStore.identity(info.settings);
        if (was.equals(is)) {
            return;
        }
        final ListsState s = ProxyListsStore.get();
        final ListsState.ProxyMeta old = s.proxies.get(was);
        final boolean dropped = old != null && old.removedFromList; // its list has it no more: it was only kept for the user
        boolean listHasIt = false;
        for (Iterator<ListsState.Membership> it = s.memberships.iterator(); it.hasNext(); ) {
            final ListsState.Membership m = it.next();
            if (!m.proxyId.equals(was)) {
                continue;
            }
            final ListsState.ListInfo l = s.list(m.listId);
            final boolean hasSource = l != null && "url".equals(l.sourceType);
            if (!hasSource) {
                m.proxyId = is; // if it is there twice now, reconcile() keeps one
            } else if (dropped) {
                it.remove();
            } else {
                listHasIt = true;
            }
        }
        if (old != null) {
            final ListsState.ProxyMeta now = ProxyListsStore.meta(is, true);
            now.pinned |= old.pinned;
            if (!TextUtils.isEmpty(old.customName)) {
                now.customName = old.customName;
            }
            old.pinned = false;
            old.customName = null;
        }
        // One object for each: the screens know a proxy by it, and the one in use, too.
        boolean inUseAlready = false;
        for (int i = SharedConfig.proxyList.size() - 1; i >= 0; i--) {
            final SharedConfig.ProxyInfo other = SharedConfig.proxyList.get(i);
            if (other != info && is.equals(ProxyListsStore.identity(other.settings))) {
                if (other == SharedConfig.currentProxy) {
                    inUseAlready = true;
                } else {
                    SharedConfig.proxyList.remove(i);
                }
            }
        }
        if (listHasIt && !ProxyListsStore.proxiesById().containsKey(was)) {
            final SharedConfig.ProxyInfo own = new SharedConfig.ProxyInfo(before);
            SharedConfig.proxyList.add(SharedConfig.proxyList.indexOf(info) + 1, own);
            ProxyListsStore.restoreResult(own);
        }
        if (inUseAlready) {
            SharedConfig.proxyList.remove(info);
        } else {
            info.checking = info.available = false; // that was the old one's result
            info.ping = info.availableCheckTime = 0;
            ProxyListsStore.restoreResult(info);
        }
        AndroidUtilities.runOnUIThread(() -> notifyUpdated(null)); // once they are saved
    }

    /** What "Delete" took away, to put it back with Undo (round 12). */
    public static final class Deleted {
        final SharedConfig.ProxyInfo info;
        final ProxySettings settings;                      // as they were: it may be edited since, if it was only out of one list
        final int index;                                   // its place in SharedConfig.proxyList
        final String id;
        final long at = System.currentTimeMillis();
        final List<ListsState.Membership> memberships = new ArrayList<>();
        final List<String> blockedIn = new ArrayList<>();  // lists that now keep it out of their updates
        ListsState.ProxyMeta meta;

        Deleted(SharedConfig.ProxyInfo info, int index, String id) {
            this.info = info;
            this.settings = info.settings;
            this.index = index;
            this.id = id;
        }

        /** Whether a list with a source now keeps it out of its updates (the bulletin says so). */
        public boolean keptOutOfLists() {
            return !blockedIn.isEmpty();
        }
    }

    /**
     * Round 12, the owner: "you can't delete a proxy". Deletes it from the app, from every list it is in; the lists
     * with a source remember it, so their updates do not bring it back (Edit List can restore them). Never the proxy
     * in use (the menus do not offer it); the one chosen while Use Proxy is off can go, as in Telegram's own Delete.
     * @return what Undo needs, or null if nothing was deleted
     */
    public static Deleted deleteProxy(SharedConfig.ProxyInfo info) {
        final Deleted d = deleteOne(info);
        if (d != null) {
            SharedConfig.saveProxyList(); // reconcile() drops its memberships and metadata with it
            notifyUpdated(null);
        }
        return d;
    }

    /**
     * Round 13, Delete in the selection: several at once, with one save and one update of the screens. The proxy in
     * use is left out (as in a proxy's menu). @return what Undo needs, one entry per proxy deleted
     */
    public static List<Deleted> deleteProxies(List<SharedConfig.ProxyInfo> infos) {
        final List<Deleted> out = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : new ArrayList<>(infos)) {
            final Deleted d = deleteOne(info);
            if (d != null) {
                out.add(d);
            }
        }
        if (!out.isEmpty()) {
            SharedConfig.saveProxyList();
            notifyUpdated(null);
        }
        return out;
    }

    private static Deleted deleteOne(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null || info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled()) {
            return null;
        }
        final int index = SharedConfig.proxyList.indexOf(info);
        if (index < 0) {
            return null;
        }
        final String id = ProxyListsStore.identity(info.settings);
        final Deleted d = new Deleted(info, index, id);
        final ListsState s = ProxyListsStore.get();
        for (ListsState.Membership m : new ArrayList<>(s.memberships)) {
            if (m.proxyId.equals(id)) {
                d.memberships.add(m);
                final ListsState.ListInfo l = s.list(m.listId);
                if (l != null && "url".equals(l.sourceType) && l.deleted.add(id)) {
                    d.blockedIn.add(l.id);
                }
            }
        }
        d.meta = s.proxies.get(id);
        // Another ProxyInfo with the same settings (an edit can make one) goes too: the lists know one identity.
        for (int i = SharedConfig.proxyList.size() - 1; i >= 0; i--) {
            final SharedConfig.ProxyInfo other = SharedConfig.proxyList.get(i);
            if (other != info && other != SharedConfig.currentProxy && id.equals(ProxyListsStore.identity(other.settings))) {
                SharedConfig.proxyList.remove(i);
            }
        }
        if (info == SharedConfig.currentProxy) {
            SharedConfig.deleteProxy(info); // Telegram's own: also forgets it as the chosen proxy; saves the list
        } else {
            SharedConfig.proxyList.remove(info);
        }
        return d;
    }

    /** Undo of {@link #deleteProxy}: the proxy, its lists, its name, pin and checks come back. */
    public static void undoDelete(Deleted d) {
        if (d != null) {
            undoDeletes(java.util.Collections.singletonList(d));
        }
    }

    /**
     * Undo of {@link #deleteProxies}: each comes back to its place (the last deleted first). A list's update may have come in
     * between. If it has brought the proxy back, as a new one, that one gets the last result, the name and the pin (REVIEW R223).
     * If it no longer had the proxy, the next update must see that: it goes through the whole list, also one that has not changed
     * since (R225: the source's "not modified" kept such a proxy in the list for ever).
     */
    public static void undoDeletes(List<Deleted> deleted) {
        if (deleted == null || deleted.isEmpty()) {
            return;
        }
        final ListsState s = ProxyListsStore.get();
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        for (int i = deleted.size() - 1; i >= 0; i--) {
            final Deleted d = deleted.get(i);
            final SharedConfig.ProxyInfo there = byId.get(d.id);
            if (there == null) {
                final SharedConfig.ProxyInfo back = d.info.settings == d.settings ? d.info : new SharedConfig.ProxyInfo(d.settings);
                SharedConfig.proxyList.add(Math.max(0, Math.min(d.index, SharedConfig.proxyList.size())), back);
                byId.put(d.id, back);
            }
            for (ListsState.Membership m : d.memberships) {
                final ListsState.ListInfo l = s.list(m.listId);
                if (l != null && ProxyListsStore.membership(m.proxyId, m.listId) == null) {
                    s.memberships.add(m);
                    if (l.lastUpdatedAt >= d.at) {
                        l.etag = null;
                        l.lastModified = null;
                    }
                }
            }
            for (String listId : d.blockedIn) {
                final ListsState.ListInfo l = s.list(listId);
                if (l != null) {
                    l.deleted.remove(d.id);
                }
            }
            final ListsState.ProxyMeta now = s.proxies.get(d.id);
            if (d.meta != null && now == null) {
                s.proxies.put(d.id, d.meta);
                if (there != null) {
                    ProxyListsStore.restoreResult(there);
                }
            } else if (d.meta != null) { // it has been checked since: that result is the last one
                now.pinned |= d.meta.pinned;
                if (TextUtils.isEmpty(now.customName)) {
                    now.customName = d.meta.customName;
                }
            }
        }
        SharedConfig.saveProxyList();
        notifyUpdated(null);
    }

    /** Whether the proxy is in My Proxies, the user's own (round 13: "Save to My Proxies" is offered otherwise). */
    public static boolean isInMyProxies(SharedConfig.ProxyInfo info) {
        return info != null && info.settings != null
                && ProxyListsStore.membership(ProxyListsStore.identity(info.settings), ListMerger.MY_PROXIES) != null;
    }

    /**
     * "Save to My Proxies" (round 13): the proxies join My Proxies as well, so they stay when their lists drop them.
     * @return how many were not in My Proxies yet
     */
    public static int saveToMyProxies(List<SharedConfig.ProxyInfo> infos) {
        int saved = 0;
        for (SharedConfig.ProxyInfo info : infos) {
            if (info == null || info.settings == null || !SharedConfig.proxyList.contains(info)) {
                continue;
            }
            final String id = ProxyListsStore.identity(info.settings);
            if (ProxyListsStore.membership(id, ListMerger.MY_PROXIES) == null) {
                ProxyListsStore.addMembership(id, ListMerger.MY_PROXIES);
                saved++;
            }
        }
        if (saved > 0) {
            ProxyListsStore.save();
            notifyUpdated(ListMerger.MY_PROXIES);
        }
        return saved;
    }

    /** The proxies' links, with their names (SPEC §2), one per paragraph: Copy and Share of a selection. */
    public static String linksText(List<SharedConfig.ProxyInfo> infos, String listId) {
        final StringBuilder links = new StringBuilder();
        for (SharedConfig.ProxyInfo info : infos) {
            if (links.length() > 0) {
                links.append("\n\n");
            }
            links.append(shareLink(info, listId));
        }
        return links.toString();
    }

    /** Proxies deleted from a list that its updates keep out (round 12). */
    public static int deletedCount(String listId) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        return l == null ? 0 : l.deleted.size();
    }

    /** Edit List's "Restore Deleted Proxies": the list's next update brings them back; it is started now. */
    public static void restoreDeleted(String listId) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || l.deleted.isEmpty()) {
            return;
        }
        l.deleted.clear();
        l.etag = null;          // a 304 would keep them out until the list changes
        l.lastModified = null;
        ProxyListsStore.save();
        // The user waits for them, so it runs as Update Now does (R184). An update that is running already was asked with
        // the old ETag, and its 304 brings nothing back (REVIEW R188): stopped, and this one instead of it.
        final ProxyListsController c = getInstance();
        c.nextGeneration(listId);
        c.updating.remove(listId);
        c.lastManualUpdate.remove(listId);
        c.updateList(listId, true);
        notifyUpdated(listId);
    }

    // ------------------------------------------------------------------ Remove unavailable (round 16, H4, R16, R169)

    /**
     * The proxies of a list (or My Proxies) that "Remove unavailable" takes, in the list's order: their last stored
     * check failed (ProxyHealth.qualifiesForRemoval; since round 12 a stored failure is the second in a row, §5.4), and
     * none is being checked now. Never the chosen proxy, never a pinned one. A row saying "Unavailable" is not enough:
     * one never checked says so too, and so does a failure auto-switch saw, which is not stored (round 12).
     */
    public static List<SharedConfig.ProxyInfo> unavailableIn(String listId) {
        final List<SharedConfig.ProxyInfo> out = new ArrayList<>();
        if (listId == null) {
            return out;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        for (SharedConfig.ProxyInfo info : members(listId)) {
            if (info.settings == null || info.available || info.checking || scheduler.isPending(info)) {
                continue;
            }
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
            if (ProxyHealth.qualifiesForRemoval(meta, info == SharedConfig.currentProxy)) {
                out.add(info);
            }
        }
        return out;
    }

    /**
     * Unavailable as the rows show it, but kept by "Remove unavailable" because they are pinned or the chosen proxy (the
     * dialog says so when there are any).
     */
    public static int unavailableKept(String listId) {
        int kept = 0;
        if (listId == null) {
            return 0;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        for (SharedConfig.ProxyInfo info : members(listId)) {
            if (info.settings == null || info.available || info.checking || scheduler.isPending(info)) {
                continue;
            }
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
            if (ProxyHealth.lastCheckFailed(meta) && !ProxyHealth.qualifiesForRemoval(meta, info == SharedConfig.currentProxy)) {
                kept++;
            }
        }
        return kept;
    }

    /** Whether any of these proxies is also in another list, or in My Proxies (they stay there). */
    public static boolean anyAlsoElsewhere(List<SharedConfig.ProxyInfo> infos, String listId) {
        final Map<String, Set<String>> listsOf = ProxyListsStore.listsOfProxy();
        for (SharedConfig.ProxyInfo info : infos) {
            final Set<String> lists = listsOf.get(ProxyListsStore.identity(info.settings));
            if (lists != null && lists.size() > 1 && lists.contains(listId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Round 16, "Remove unavailable" (H4; Telegram's own tracker asked for it, REVIEW R16): takes the list's
     * unavailable proxies out of it, with one Undo ({@link #undoDeletes}). Which ones is decided again here, not when the
     * dialog opened (a check may have answered since). A proxy that is only in this list leaves the app, as Delete does;
     * one that is also in another list, or in My Proxies, stays there. A list with a link keeps them out of its updates
     * (Edit List restores them).
     * @return what Undo needs, one entry per proxy taken out
     */
    public static List<Deleted> removeUnavailable(String listId) {
        final List<Deleted> out = new ArrayList<>();
        if (listId == null || ProxyListsStore.get().list(listId) == null) {
            return out;
        }
        final Map<String, Set<String>> listsOf = ProxyListsStore.listsOfProxy();
        for (SharedConfig.ProxyInfo info : unavailableIn(listId)) {
            // A member of this list: only here, it leaves the app; also elsewhere, it leaves this list only.
            final String id = ProxyListsStore.identity(info.settings);
            final Set<String> lists = listsOf.get(id);
            final Deleted d = lists != null && lists.size() > 1 ? leaveList(info, id, listId) : deleteOne(info);
            if (d != null) {
                out.add(d);
            }
        }
        if (!out.isEmpty()) {
            SharedConfig.saveProxyList(); // reconcile() drops the memberships and metadata of those that left the app
            notifyUpdated(null);
        }
        return out;
    }

    /** Out of one list only: the proxy stays in its other lists (or My Proxies); a list with a link keeps it out. */
    private static Deleted leaveList(SharedConfig.ProxyInfo info, String id, String listId) {
        final ListsState.Membership m = ProxyListsStore.membership(id, listId);
        if (m == null) {
            return null;
        }
        final Deleted d = new Deleted(info, SharedConfig.proxyList.indexOf(info), id);
        d.memberships.add(m);
        ProxyListsStore.removeMembership(id, listId);
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l != null && "url".equals(l.sourceType) && l.deleted.add(id)) {
            d.blockedIn.add(listId);
        }
        return d; // no meta: the proxy and what is known of it stay in the app
    }

    /** The proxies of a list, in the list's order. */
    public static List<SharedConfig.ProxyInfo> members(String listId) {
        final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
        final List<SharedConfig.ProxyInfo> out = new ArrayList<>();
        for (String id : ProxyListsStore.membersOf(listId)) {
            final SharedConfig.ProxyInfo info = byId.get(id);
            if (info != null) {
                out.add(info);
            }
        }
        return out;
    }

    /** The user wants no proxy tested by itself (REVIEW R258): no text says then that it will be. */
    public static boolean isAutoTestOff() {
        return ProxyCheckScheduler.getInstance().autoTest() == ProxyCheckScheduler.AUTO_TEST_OFF;
    }

    /** "Update now" with its bulletins (the list screen and the dialog of an added list's link). */
    public static void updateNow(String listId) {
        final Set<String> before = new HashSet<>(ProxyListsStore.membersOf(listId));
        final boolean started = getInstance().updateList(listId, true, (l, problem, notModified) -> {
            if (problem == null) {
                // Its new proxies, and those not checked for 15 minutes (round 13: "Test All" checks them all again).
                ProxyCheckScheduler.getInstance().checkStale(members(l.id));
            }
            if (problem != null) {
                bulletin(Bulletin.TYPE_ERROR, failureText(false, problem));
            } else if (notModified) {
                bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListUpToDate, displayTitle(l)));
            } else if (Problem.fromCode(l.lastError) != null) {
                // Updated, but new proxies were left out for the total cap (R133): that is what the user must know.
                bulletin(Bulletin.TYPE_ERROR, failureText(false, Problem.fromCode(l.lastError)));
            } else {
                // PLAN §3.8: what changed, "+3 new · −2 removed"; the count alone when only names or order changed.
                final Set<String> after = ProxyListsStore.membersOf(l.id);
                int added = 0, removed = 0;
                for (String id : after) {
                    if (!before.contains(id)) {
                        added++;
                    }
                }
                for (String id : before) {
                    if (!after.contains(id)) {
                        removed++;
                    }
                }
                bulletin(Bulletin.TYPE_SUCCESS, added == 0 && removed == 0
                        ? LocaleController.formatString(R.string.ProxyListUpdated, displayTitle(l), after.size())
                        : LocaleController.formatString(R.string.ProxyListUpdatedDiff, displayTitle(l), added, removed));
            }
        });
        if (!started) {
            final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
            if (l == null || !"url".equals(l.sourceType)) {
                return;
            }
            if (getInstance().isUserUpdating(listId)) {
                bulletin(Bulletin.TYPE_ERROR, LocaleController.getString(R.string.ProxyListUpdateBusy));
            } else {
                // Updated less than 10 s ago (the debounce, §5.1): that result stands. Saying "an update is already
                // running" here was not true (REVIEW R135).
                final String error = lastErrorText(l);
                bulletin(error != null ? Bulletin.TYPE_ERROR : Bulletin.TYPE_SUCCESS,
                        error != null ? error : LocaleController.formatString(R.string.ProxyListUpToDate, displayTitle(l)));
            }
        }
    }

    /** PLAN §3.8: shown only when auto-switch changed the proxy (stickiness keeps it rare). */
    public static void switchedBulletin(SharedConfig.ProxyInfo info, long pingMs) {
        final String id = ProxyListsStore.identity(info.settings);
        final ListsState.ProxyMeta meta = ProxyListsStore.meta(id, false);
        // The name the rows show: the user's own first (Rename), then the one a list gives (REVIEW R139).
        String name = meta != null && !TextUtils.isEmpty(meta.customName) ? meta.customName : null;
        if (name == null) {
            for (ListsState.Membership m : ProxyListsStore.get().memberships) {
                if (m.proxyId.equals(id) && !TextUtils.isEmpty(m.providerName)) {
                    name = m.providerName;
                    break;
                }
            }
        }
        if (name == null) {
            name = info.settings.getAddress();
        }
        bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListSwitchedTo, name, (int) pingMs));
    }

    public static String hostOf(String url) {
        try {
            final String host = Uri.parse(url).getHost();
            return host != null ? host : url;
        } catch (Exception e) {
            return url;
        }
    }

    public static String displayTitle(ListsState.ListInfo l) {
        if (!TextUtils.isEmpty(l.title)) {
            return l.title;
        }
        if (!TextUtils.isEmpty(l.providerTitle)) {
            return l.providerTitle;
        }
        return "url".equals(l.sourceType) ? hostOf(l.sourceValue) : l.sourceValue;
    }

    /** The reason part of a network or HTTP failure, e.g. "the connection timed out". */
    private static String reason(Problem p, boolean withWait) {
        if (p.failure == FetchPolicy.Failure.HTTP) {
            if (p.httpCode == 429) {
                if (!withWait || p.retryAfterMs <= 0) {
                    return LocaleController.getString(R.string.ProxyListReasonBusy);
                }
                final long seconds = (p.retryAfterMs + 999) / 1000;
                return seconds < 60
                        ? LocaleController.formatString(R.string.ProxyListReasonBusySeconds, (int) seconds)
                        : LocaleController.formatString(R.string.ProxyListReasonBusyMinutes, (int) ((seconds + 59) / 60));
            }
            return LocaleController.formatString(R.string.ProxyListReasonServer, p.httpCode);
        }
        if (p.kind == null) {
            return LocaleController.getString(R.string.ProxyListReasonNoConnection);
        }
        switch (p.kind) {
            case TIMEOUT:
                return LocaleController.getString(R.string.ProxyListReasonTimeout);
            case DNS:
                return LocaleController.getString(R.string.ProxyListReasonDns);
            case TLS:
                return LocaleController.getString(R.string.ProxyListReasonTls);
            case CONNECT:
                return LocaleController.getString(R.string.ProxyListReasonConnect);
            case RESET:
                return LocaleController.getString(R.string.ProxyListReasonReset);
            case REDIRECT:
                return LocaleController.getString(R.string.ProxyListReasonRedirect);
            case OTHER:
            default:
                return LocaleController.getString(R.string.ProxyListReasonNoConnection);
        }
    }

    /** A whole sentence for a bulletin: "Can't add the list: …" or "Can't update: …", or a standalone sentence. */
    public static String failureText(boolean adding, Problem p) {
        switch (p.failure) {
            case NETWORK:
            case HTTP:
                return LocaleController.formatString(adding ? R.string.ProxyListCantAdd : R.string.ProxyListCantUpdate, reason(p, true));
            case TOO_LARGE:
                return LocaleController.getString(R.string.ProxyListErrorTooLarge);
            case ACCESS_ENDED:
                return LocaleController.getString(R.string.ProxyListErrorAccessEnded);
            case LIST_CAP:
                return LocaleController.formatString(R.string.ProxyListErrorListLimit, Limits.MAX_LISTS);
            case PROXY_CAP:
                return LocaleController.formatString(R.string.ProxyListErrorProxyLimit, Limits.MAX_TOTAL_PROXIES);
            case NOT_A_LIST:
            default:
                return LocaleController.getString(R.string.ProxyListErrorNotAList);
        }
    }

    /** "Last error: …" for list info, from the stored code; null if there is none or it is not readable. */
    public static String lastErrorText(ListsState.ListInfo l) {
        final Problem p = Problem.fromCode(l.lastError);
        if (p == null) {
            return null;
        }
        final String text;
        if (p.failure == FetchPolicy.Failure.NETWORK || p.failure == FetchPolicy.Failure.HTTP) {
            text = reason(p, false);
        } else {
            text = failureText(false, p);
        }
        return LocaleController.formatString(R.string.ProxyListLastError, text);
    }

    private static void bulletin(int type, String text) {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, type, text);
    }

    /**
     * REVIEW R180: a link with a proxy's fields that is not a valid proxy (a server without a port, an empty server).
     * Said here, as Telegram Desktop does ("The proxy link is invalid."), instead of opening the path as a username:
     * t.me/proxy is the username of a person (R177), and t.me/webproxy of someone's channel.
     */
    public static void showInvalidProxyLink() {
        bulletin(Bulletin.TYPE_ERROR, LocaleController.getString(R.string.ProxyLinkInvalid));
    }

    // ------------------------------------------------------------------ list link (M2: plain dialogs; M4 brings the sheet)

    /** Called for a list link before the proxy-link parser (SPEC §3, R29); works before login for URL sources. */
    public static void showAddListAlert(Activity activity, ProxyListLink link) {
        if (activity != null && link != null && org.telegram.ui.Components.ProxyListAddSheet.show(link)) {
            return; // M4: the sheet with a preview (PLAN §3.4); the dialog below stays for when no screen is up
        }
        if (activity == null) {
            return;
        }
        if (link == null) {
            bulletin(Bulletin.TYPE_ERROR, LocaleController.getString(R.string.ProxyListInvalidLink));
            return;
        }
        if (link.source != ProxyListLink.Source.URL) {
            bulletin(Bulletin.TYPE_ERROR, LocaleController.getString(R.string.ProxyListChannelNotYet));
            return;
        }
        final ListsState.ListInfo existing = findList(link);
        if (existing != null) {
            showManageListAlert(activity, existing);
            return;
        }
        final String host = hostOf(link.value);
        final String title = !TextUtils.isEmpty(link.name) ? link.name : host;
        new AlertDialog.Builder(activity)
                .setTitle(LocaleController.getString(R.string.ProxyListAddTitle))
                .setMessage(LocaleController.formatString(isAutoTestOff() ? R.string.ProxyListAddTextNoTest : R.string.ProxyListAddText, title, host))
                .setPositiveButton(LocaleController.getString(R.string.ProxyListAddButton), (dialog, which) -> {
                    // With quick retries a bad network can take a while: the spinner offers "Stop" (upstream pattern).
                    final AlertDialog progress = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
                    final Runnable[] cancel = new Runnable[1];
                    progress.setCanCancel(true);
                    progress.setOnCancelListener(d -> {
                        if (cancel[0] != null) {
                            cancel[0].run();
                        }
                    });
                    progress.showDelayed(300);
                    cancel[0] = getInstance().addList(link, (list, existed, problem, proxies) -> {
                        try {
                            progress.dismiss();
                        } catch (Exception ignore) {
                        }
                        if (problem != null) {
                            bulletin(Bulletin.TYPE_ERROR, failureText(true, problem));
                        } else if (list == null) {
                            // an earlier tap on the same link is still adding it and will report
                        } else if (existed) {
                            bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListAlreadyAdded, displayTitle(list)));
                        } else {
                            bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListAdded, displayTitle(list), proxies));
                        }
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .show();
    }

    /**
     * M2 only, until the list screen exists (M4): a list link that is already added offers Update Now and Remove,
     * so a test list can be refreshed and removed without clearing app data. Shows the last error, if any.
     */
    public static void showManageListAlert(Activity activity, ListsState.ListInfo list) {
        final String host = "url".equals(list.sourceType) ? hostOf(list.sourceValue) : list.sourceValue;
        String message = LocaleController.formatString(R.string.ProxyListExistingText, ProxyListsStore.membersOf(list.id).size(), host);
        final String lastError = lastErrorText(list);
        if (lastError != null) {
            message = message + "\n" + lastError;
        }
        new AlertDialog.Builder(activity)
                .setTitle(displayTitle(list))
                .setMessage(message)
                .setPositiveButton(LocaleController.getString(R.string.ProxyListUpdateNow), (dialog, which) -> updateNow(list.id))
                .setNegativeButton(LocaleController.getString(R.string.ProxyListRemoveButton), (dialog, which) -> confirmRemove(activity, list, null))
                .setNeutralButton(LocaleController.getString(R.string.Close), null)
                .makeRed(AlertDialog.BUTTON_NEGATIVE)
                .show();
    }

    /** @param onRemoved runs after the list is removed (the list screen closes itself), or null */
    public static void confirmRemove(Activity activity, ListsState.ListInfo list, Runnable onRemoved) {
        final String title = displayTitle(list);
        new AlertDialog.Builder(activity)
                .setTitle(LocaleController.getString(R.string.ProxyListRemoveTitle))
                .setMessage(LocaleController.formatString(R.string.ProxyListRemoveText, title))
                .setPositiveButton(LocaleController.getString(R.string.ProxyListRemoveButton), (dialog, which) -> {
                    getInstance().removeList(list.id);
                    bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListRemoved, title));
                    if (onRemoved != null) {
                        onRemoved.run();
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .show();
    }
}
