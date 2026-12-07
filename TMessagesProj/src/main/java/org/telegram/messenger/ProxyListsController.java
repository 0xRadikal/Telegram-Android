package org.telegram.messenger;

import android.app.Activity;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;

import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.FetchPolicy;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListDocument;
import org.telegram.utils.proxy.lists.ListDocumentParser;
import org.telegram.utils.proxy.lists.ListFetcher;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyLink;
import org.telegram.utils.proxy.lists.ProxyListLink;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.Bulletin;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Proxy Lists (SPEC §5): adding URL lists, refreshing them in the foreground, and merging them into
 * SharedConfig.proxyList. Network and parsing run on a dedicated queue; every change to the proxy collection
 * happens on the UI thread, in one step, and stale results are dropped by a per-list generation counter (§5.3).
 */
public final class ProxyListsController {

    public interface AddCallback {
        /**
         * @param list    the list (new, or the one that already existed), or null on failure
         * @param existed true if the link named a list that is already added
         * @param failure null on success
         * @param proxies proxies in the list after the merge
         */
        void onResult(ListsState.ListInfo list, boolean existed, FetchPolicy.Failure failure, int httpCode, int proxies);
    }

    public interface UpdateCallback {
        /** @param failure null on success; notModified: the server answered 304 */
        void onResult(ListsState.ListInfo list, FetchPolicy.Failure failure, int httpCode, boolean notModified);
    }

    private static final class FetchResult {
        boolean notModified;
        FetchPolicy.Failure failure;
        int httpCode = -1;
        ListDocument document;
        boolean viaMirror;
        String etag;
        String lastModified;
        // The document converted with the app's own rules (ProxySettings), in source order, deduplicated.
        final List<String> ids = new ArrayList<>();
        final Map<String, ProxySettings> settings = new HashMap<>();
        final Map<String, ListDocument.Entry> entries = new HashMap<>();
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

    private DispatchQueue queue;
    private final Map<String, Integer> generations = new HashMap<>();
    private final Set<String> updating = new HashSet<>();
    private final Set<String> adding = new HashSet<>();
    private final Map<String, Long> lastManualUpdate = new HashMap<>();
    private boolean resumed;
    private final Runnable dueCheck = this::checkDue;

    private ProxyListsController() {
    }

    private DispatchQueue queue() {
        if (queue == null) {
            queue = new DispatchQueue("proxyListsQueue");
        }
        return queue;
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

    /** SharedConfig.addProxy() found the proxy already present: the user added it on purpose, so it is theirs too. */
    public static void onUserAddedExistingProxy(SharedConfig.ProxyInfo info) {
        try {
            final String id = ProxyListsStore.identity(info.settings);
            if (ProxyListsStore.membership(id, ListMerger.MY_PROXIES) == null) {
                ProxyListsStore.addMembership(id, ListMerger.MY_PROXIES);
                ProxyListsStore.save();
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    /** LaunchActivity.onResume(): refreshes happen only in the foreground (§5.1). */
    public void onAppResumed() {
        try {
            resumed = true;
            checkDue();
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
            if (!"url".equals(l.sourceType)) {
                continue;
            }
            final int hours = FetchPolicy.intervalHours(l.updateIntervalHours, l.metaUpdateIntervalHours);
            if (FetchPolicy.isDue(now, l.lastUpdatedAt, l.lastAttemptAt, l.failStreak, hours)) {
                updateList(l.id, false);
            } else {
                next = Math.min(next, FetchPolicy.nextDueAt(l.lastUpdatedAt, l.lastAttemptAt, l.failStreak, hours));
            }
        }
        if (next != Long.MAX_VALUE) {
            final long delay = Math.max(60_000L, Math.min(6 * 3_600_000L, next - now));
            AndroidUtilities.runOnUIThread(dueCheck, delay);
        }
    }

    // ------------------------------------------------------------------ add, update, remove

    public static String listIdentity(ListsState.ListInfo l) {
        if ("url".equals(l.sourceType)) {
            return ProxyListLink.normalizeUrl(l.sourceValue);
        } else if ("channel".equals(l.sourceType)) {
            return "channel:" + l.sourceValue.toLowerCase(java.util.Locale.ROOT);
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
     * The callback always runs exactly once; list == null with existed == true means an earlier call for the
     * same link is still in progress.
     */
    public void addList(ProxyListLink link, AddCallback callback) {
        final ListsState.ListInfo existing = findList(link);
        if (existing != null) {
            callback.onResult(existing, true, null, 0, ProxyListsStore.membersOf(existing.id).size());
            return;
        }
        if (countLists() >= Limits.MAX_LISTS) {
            callback.onResult(null, false, FetchPolicy.Failure.LIST_CAP, 0, 0);
            return;
        }
        final String identity = link.identity();
        if (!adding.add(identity)) {
            callback.onResult(null, true, null, 0, 0); // the same link tapped twice: the first attempt reports
            return;
        }
        final ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "l" + UUID.randomUUID().toString().replace("-", "");
        l.title = link.name;
        l.sourceType = "url";
        l.sourceValue = link.value;
        fetch(l, false, result -> {
            adding.remove(identity);
            final ListsState.ListInfo raced = findList(link);
            if (raced != null) {
                callback.onResult(raced, true, null, 0, ProxyListsStore.membersOf(raced.id).size());
                return;
            }
            if (result.failure != null) {
                callback.onResult(null, false, result.failure, result.httpCode, 0);
                return;
            }
            if (result.ids.isEmpty()) {
                callback.onResult(null, false, FetchPolicy.Failure.NOT_A_LIST, 0, 0);
                return;
            }
            if (countLists() >= Limits.MAX_LISTS) {
                callback.onResult(null, false, FetchPolicy.Failure.LIST_CAP, 0, 0);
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
                callback.onResult(null, false, FetchPolicy.Failure.PROXY_CAP, 0, 0); // §5.2: refused, with the reason
                return;
            }
            ProxyListsStore.get().lists.add(l);
            l.lastAttemptAt = System.currentTimeMillis();
            apply(l, result, result.ids);
            callback.onResult(l, false, null, 200, ProxyListsStore.membersOf(l.id).size());
        });
    }

    /** Refreshes one URL list (UI thread). A manual "Update now" is debounced (§5.1). */
    public boolean updateList(String listId, boolean manual) {
        return updateList(listId, manual, null);
    }

    /**
     * @return false if nothing was started (not a URL list, already updating, or a manual update within 10 s);
     * otherwise the callback, if any, runs once with the result unless the list is removed meanwhile
     */
    public boolean updateList(String listId, boolean manual, UpdateCallback callback) {
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || !"url".equals(l.sourceType) || updating.contains(listId)) {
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
        updating.add(listId);
        l.lastAttemptAt = now;
        fetch(l, true, result -> {
            updating.remove(listId);
            final ListsState.ListInfo current = ProxyListsStore.get().list(listId);
            if (current != l) {
                return; // removed while fetching
            }
            if (result.notModified) {
                l.lastUpdatedAt = System.currentTimeMillis();
                l.failStreak = 0;
                l.lastError = null;
                ProxyListsStore.save();
                notifyUpdated(listId);
                if (callback != null) {
                    callback.onResult(l, null, 304, true);
                }
                return;
            }
            if (result.failure == null && result.ids.isEmpty()) {
                result.failure = FetchPolicy.Failure.NOT_A_LIST;
            }
            if (result.failure != null) {
                l.failStreak++;
                l.lastError = result.failure.name() + (result.httpCode > 0 ? " " + result.httpCode : "");
                ProxyListsStore.save(); // nothing else changes (§5.3: a bad response changes nothing)
                notifyUpdated(listId);
                if (callback != null) {
                    callback.onResult(l, result.failure, result.httpCode, false);
                }
                return;
            }
            // §5.2: an update that would pass the total cap adds no new proxies but keeps the existing ones.
            final Map<String, SharedConfig.ProxyInfo> byId = ProxyListsStore.proxiesById();
            final List<String> fresh = new ArrayList<>(result.ids);
            int newProxies = 0;
            for (String id : fresh) {
                if (!byId.containsKey(id)) {
                    newProxies++;
                }
            }
            if (newProxies > 0 && SharedConfig.proxyList.size() + newProxies > Limits.MAX_TOTAL_PROXIES) {
                for (int i = fresh.size() - 1; i >= 0; i--) {
                    if (!byId.containsKey(fresh.get(i))) {
                        fresh.remove(i);
                    }
                }
                // Not stored as "seen": otherwise a 304 would keep the skipped entries out after space is freed.
                result.etag = null;
                result.lastModified = null;
            }
            apply(l, result, fresh);
            if (callback != null) {
                callback.onResult(l, null, 200, false);
            }
        });
        return true;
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
        return next;
    }

    private void fetch(ListsState.ListInfo l, boolean conditional, FetchDone done) {
        final int generation = nextGeneration(l.id);
        final String listId = l.id;
        final String url = l.sourceValue;
        final String etag = conditional ? l.etag : null;
        final String lastModified = conditional ? l.lastModified : null;
        final boolean personal = l.personal;
        final List<String> mirrors = new ArrayList<>(l.mirrors);
        final String lastPrimaryChannel = l.providerChannel;
        queue().postRunnable(() -> {
            final FetchResult result = fetchBlocking(url, etag, lastModified, personal, mirrors, lastPrimaryChannel);
            AndroidUtilities.runOnUIThread(() -> {
                final Integer g = generations.get(listId);
                if (g == null || g != generation) {
                    updating.remove(listId); // superseded or removed: a stale result is dropped (§5.3)
                    return;
                }
                done.run(result);
            });
        });
    }

    private static FetchResult fetchBlocking(String url, String etag, String lastModified, boolean personal,
                                             List<String> mirrors, String lastPrimaryChannel) {
        final FetchResult r = new FetchResult();
        try {
            final ListFetcher.Response response = ListFetcher.get(url, etag, lastModified);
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
        } catch (ListDocumentParser.TooLargeException e) {
            r.failure = FetchPolicy.Failure.TOO_LARGE;
            return r;
        } catch (IOException e) {
            r.failure = FetchPolicy.Failure.NETWORK;
        } catch (RuntimeException e) {
            FileLog.e(e);
            r.failure = FetchPolicy.Failure.NETWORK;
        }
        if (FetchPolicy.mayTryMirror(personal, r.httpCode, mirrors.size())) {
            for (String mirror : mirrors) {
                try {
                    final ListFetcher.Response response = ListFetcher.get(mirror, null, null);
                    if (response.code != 200) {
                        continue;
                    }
                    final ListDocument document = ListDocumentParser.parse(response.body, response.headers);
                    if (!document.isUsable() || !FetchPolicy.mirrorContentAccepted(lastPrimaryChannel, document.meta.channel)) {
                        continue;
                    }
                    r.failure = null;
                    r.httpCode = 200;
                    r.document = document;
                    r.viaMirror = true;
                    convert(r);
                    return r;
                } catch (Exception ignore) {
                    // try the next mirror
                }
            }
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

    private static String currentProxyId() {
        return SharedConfig.currentProxy != null ? ProxyListsStore.identity(SharedConfig.currentProxy.settings) : null;
    }

    /** Applies a usable document to the proxy collection and saves both keys together (UI thread). */
    private void apply(ListsState.ListInfo l, FetchResult r, List<String> fresh) {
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
        }
        l.metaUpdateIntervalHours = meta.updateIntervalHours != null ? meta.updateIntervalHours : 0;
        l.lastUpdatedAt = System.currentTimeMillis();
        l.failStreak = 0;
        l.lastError = null;
        SharedConfig.saveProxyList(); // "proxy_list" and "proxy_lists_v1" in one editor
        notifyUpdated(l.id);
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

    // ------------------------------------------------------------------ list link (M2: a plain confirmation)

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

    public static String failureText(FetchPolicy.Failure failure, int httpCode) {
        switch (failure) {
            case NETWORK:
                return LocaleController.getString(R.string.ProxyListErrorNetwork);
            case HTTP:
                return LocaleController.formatString(R.string.ProxyListErrorServer, httpCode);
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

    private static void bulletin(int type, String text) {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, type, text);
    }

    /** Called for a list link before the proxy-link parser (SPEC §3, R29); works before login for URL sources. */
    public static void showAddListAlert(Activity activity, ProxyListLink link) {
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
                .setMessage(LocaleController.formatString(R.string.ProxyListAddText, title, host))
                .setPositiveButton(LocaleController.getString(R.string.ProxyListAddButton), (dialog, which) -> {
                    final AlertDialog progress = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
                    progress.setCanCancel(false);
                    progress.showDelayed(300);
                    getInstance().addList(link, (list, existed, failure, httpCode, proxies) -> {
                        try {
                            progress.dismiss();
                        } catch (Exception ignore) {
                        }
                        if (failure != null) {
                            bulletin(Bulletin.TYPE_ERROR, failureText(failure, httpCode));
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
     * so a test list can be refreshed and removed without clearing app data.
     */
    public static void showManageListAlert(Activity activity, ListsState.ListInfo list) {
        final String host = "url".equals(list.sourceType) ? hostOf(list.sourceValue) : list.sourceValue;
        new AlertDialog.Builder(activity)
                .setTitle(displayTitle(list))
                .setMessage(LocaleController.formatString(R.string.ProxyListExistingText, ProxyListsStore.membersOf(list.id).size(), host))
                .setPositiveButton(LocaleController.getString(R.string.ProxyListUpdateNow), (dialog, which) -> {
                    final boolean started = getInstance().updateList(list.id, true, (l, failure, httpCode, notModified) -> {
                        if (failure != null) {
                            bulletin(Bulletin.TYPE_ERROR, failureText(failure, httpCode));
                        } else if (notModified) {
                            bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListUpToDate, displayTitle(l)));
                        } else {
                            bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListUpdated, displayTitle(l), ProxyListsStore.membersOf(l.id).size()));
                        }
                    });
                    if (!started) {
                        bulletin(Bulletin.TYPE_ERROR, LocaleController.getString(R.string.ProxyListUpdateBusy));
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.ProxyListRemoveButton), (dialog, which) -> confirmRemove(activity, list))
                .setNeutralButton(LocaleController.getString(R.string.Close), null)
                .makeRed(AlertDialog.BUTTON_NEGATIVE)
                .show();
    }

    private static void confirmRemove(Activity activity, ListsState.ListInfo list) {
        final String title = displayTitle(list);
        new AlertDialog.Builder(activity)
                .setTitle(LocaleController.getString(R.string.ProxyListRemoveTitle))
                .setMessage(LocaleController.formatString(R.string.ProxyListRemoveText, title))
                .setPositiveButton(LocaleController.getString(R.string.ProxyListRemoveButton), (dialog, which) -> {
                    getInstance().removeList(list.id);
                    bulletin(Bulletin.TYPE_SUCCESS, LocaleController.formatString(R.string.ProxyListRemoved, title));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .show();
    }
}
