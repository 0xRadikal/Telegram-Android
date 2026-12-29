package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.text.BidiFormatter;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.ProxyRowCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ProxyRowMenu;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.CuratorCheck;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Proxy Lists (M4, REVIEW R125): one list's tab on the proxy screen. On top, the list's card: its avatar, name, how
 * many of its proxies answered (or how far the checks are), where it comes from, and Update, Share and Sort. Then
 * "Connect to the fastest" and every proxy of the list, with its ping, and Remove List at the end. Rows are not
 * re-sorted while checks run or the list moves (R21). Round 12: pinned proxies come first; a change to the list
 * (a pin, a name, a deletion, an update) keeps the rows where they are, and only a re-sort when the checks are done
 * puts them in order (before, a pin re-sorted the whole list at once, and the pinned row could leave the screen).
 */
public class ProxyListPage extends FrameLayout {

    public interface Delegate {
        /** The same as tapping a proxy of My Proxies. */
        void connectTo(SharedConfig.ProxyInfo info);

        /** Round 13: the screen's selection mode is on, in this list's tab (one tab at a time). */
        default boolean isSelecting(String listId) {
            return false;
        }

        default boolean isSelected(SharedConfig.ProxyInfo info) {
            return false;
        }

        /** Selects the proxy, or unselects it; the first one starts the selection mode in this list's tab. */
        default void toggleSelected(String listId, SharedConfig.ProxyInfo info) {
        }
    }

    private static final int ROW_CARD = 0, ROW_SHADOW = 1, ROW_FASTEST = 2, ROW_PROXY = 3, ROW_EMPTY = 4, ROW_REMOVE = 5, ROW_ADD = 6,
            ROW_HEADER = 7, ROW_UNAVAILABLE = 8;
    /** A bind that only sets the rows' selection (round 13). */
    private static final Integer PAYLOAD_SELECTION = 1;
    /** The tag of the "Connect to the fastest" row's cell, which follows the checks in place (R142). */
    private static final String TAG_FASTEST = "fastest";
    /** The tag of the "Remove N Unavailable Proxies" row's cell (round 16), whose count follows the checks in place. */
    private static final String TAG_UNAVAILABLE = "unavailable";

    /** Sort order per list for as long as the app runs: by speed unless the user chose the list's own order. */
    private static final HashMap<String, Boolean> LIST_ORDER = new HashMap<>();

    private final BaseFragment fragment;
    private final Delegate delegate;
    private final RecyclerListView listView;
    private final ListAdapter adapter;
    private final ArrayList<Integer> rowKinds = new ArrayList<>();
    private final ArrayList<SharedConfig.ProxyInfo> rowProxies = new ArrayList<>();

    private String listId;
    private ListsState.ListInfo list;
    private List<SharedConfig.ProxyInfo> members = new ArrayList<>();
    /** The proxies in the order their rows show them, kept from one rebuild to the next until a re-sort. */
    private final ArrayList<SharedConfig.ProxyInfo> shownOrder = new ArrayList<>();
    private boolean resortPending;
    /**
     * Round 13: an answer came since the last sort that the order should follow; a "Check Now" answer does not count
     * (the row the owner checked stays where it is).
     */
    private boolean orderStale;
    private boolean countsUpdatePending;
    /**
     * Round 16: how many proxies "Remove unavailable" would take now; its row shows only while it is above 0 and none
     * of the list's proxies is being checked (the card shows the checks; the action waits for their answers).
     */
    private int unavailableShown;
    // The card's counts follow the checks at most four times a second: a sweep of a big list reports many results.
    // Every card view in the list is updated, not one kept in a field: a rebuild can give the row a new view (a change
    // animation) and reuse the old one later (emulator run 48173631476: the card stayed on "100 online" while rows
    // were checked).
    private final Runnable updateCounts = this::updateCardCounts;

    public ProxyListPage(Context context, BaseFragment fragment, Delegate delegate) {
        super(context);
        this.fragment = fragment;
        this.delegate = delegate;
        // The sibling pager lets the list run under the header and the tabs (SiblingRecyclerPagerLayout.Pages).
        setClipChildren(false);
        setClipToPadding(false);

        listView = new RecyclerListView(context);
        listView.setSections();
        listView.setCaptureSectionsDecoratorAllowed(true);
        listView.setClipToPadding(false);
        listView.setVerticalScrollBarEnabled(false);
        listView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(adapter = new ListAdapter(context));
        addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && resortPending) {
                    scheduleResort();
                }
            }
        });
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rowKinds.size()) {
                return;
            }
            if (delegate.isSelecting(listId)) {
                // Round 13: in the selection mode a tap selects or unselects a proxy; the other rows wait.
                if (rowKinds.get(position) == ROW_PROXY && rowProxies.get(position) != null) {
                    delegate.toggleSelected(listId, rowProxies.get(position));
                }
                return;
            }
            switch (rowKinds.get(position)) {
                case ROW_FASTEST: {
                    // R142: the fastest that answered so far, at the moment of the tap (not when the list was built)
                    final SharedConfig.ProxyInfo best = ProxyCheckScheduler.getInstance().fastestOf(members);
                    if (best != null && SharedConfig.proxyList.contains(best)) {
                        delegate.connectTo(best);
                    } else if (best == null && countPending() == 0) {
                        testAll(); // which one is the fastest? Nobody was asked (R258), or nobody answered
                    }
                    break;
                }
                case ROW_PROXY: {
                    final SharedConfig.ProxyInfo info = rowProxies.get(position);
                    if (info != null && SharedConfig.proxyList.contains(info)) {
                        delegate.connectTo(info);
                    }
                    break;
                }
                case ROW_ADD:
                    ProxyRowMenu.showAddProxy(fragment, view, listId);
                    break;
                case ROW_REMOVE:
                    if (list != null && fragment.getParentActivity() != null) {
                        ProxyListsController.confirmRemove(fragment.getParentActivity(), list, null); // the tab goes with it
                    }
                    break;
                case ROW_UNAVAILABLE:
                    ProxyRowMenu.confirmRemoveUnavailable(fragment, listId); // round 16 (H4)
                    break;
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= rowKinds.size() || rowKinds.get(position) != ROW_PROXY) {
                return false;
            }
            final SharedConfig.ProxyInfo info = rowProxies.get(position);
            if (delegate.isSelecting(listId)) {
                delegate.toggleSelected(listId, info);
                return true;
            }
            ProxyRowMenu.show(fragment, view, info, listId, () -> {
                if (SharedConfig.proxyList.contains(info)) {
                    delegate.connectTo(info);
                }
            }, () -> {
                // Pinned rows come first: the list shows where the row went (round 12: "I pin it and it is gone").
                if (ProxyListsController.isPinned(info)) {
                    listView.smoothScrollToPosition(0);
                }
            }, () -> delegate.toggleSelected(listId, info)); // round 13: Select, then more with a tap each
            return true;
        });
    }

    public RecyclerListView getListView() {
        return listView;
    }

    public String getListId() {
        return listId;
    }

    /** Shows a list; the pager binds pages again as they come back into view. */
    public void bind(String listId) {
        final boolean other = !TextUtils.equals(this.listId, listId);
        this.listId = listId;
        if (other) {
            resortPending = false;
            shownOrder.clear();
            rebuild(true); // another list: in order at once
        } else {
            rebuild(false);
        }
    }

    /** The list's members, names, pins or order changed (proxyListsUpdated): the rows stay where they are. */
    public void rebuild() {
        rebuild(false);
    }

    /**
     * @param resort put every row in order (pinned first, then the proxy in use, then by speed or the list's own
     *               order); otherwise the rows keep their places, new ones come at the end and pinned ones first
     */
    private void rebuild(boolean resort) {
        list = listId == null ? null : ProxyListsStore.get().list(listId);
        members = list == null ? new ArrayList<>() : ProxyListsController.members(listId);
        final List<SharedConfig.ProxyInfo> ordered = new ArrayList<>(members.size());
        if (resort || shownOrder.isEmpty()) {
            orderStale = false;
            ordered.addAll(members);
            if (!isListOrder()) {
                ProxyListActivity.sortForList(ordered);
            }
            shownOrder.clear();
            shownOrder.addAll(ordered);
        } else {
            // The places stay, also of a proxy that is gone (deleted, Undo may bring it back to its place), until the
            // next re-sort; a proxy new in the list comes at the end.
            final Set<SharedConfig.ProxyInfo> known = Collections.newSetFromMap(new IdentityHashMap<>());
            known.addAll(shownOrder);
            for (SharedConfig.ProxyInfo info : members) {
                if (known.add(info)) {
                    shownOrder.add(info);
                }
            }
            final Set<SharedConfig.ProxyInfo> present = Collections.newSetFromMap(new IdentityHashMap<>());
            present.addAll(members);
            for (SharedConfig.ProxyInfo info : shownOrder) {
                if (present.remove(info)) {
                    ordered.add(info);
                }
            }
        }
        pinnedFirst(ordered); // a pinned row first; unpinned, it goes back to its place
        final boolean manual = ProxyListsController.isManual(list);
        rowKinds.clear();
        rowProxies.clear();
        addRow(ROW_CARD, null);
        if (list != null) {
            if (ordered.isEmpty() && !manual) {
                addRow(ROW_EMPTY, null);
            } else {
                addRow(ROW_SHADOW, null);
                if (!ordered.isEmpty()) {
                    addRow(ROW_HEADER, null); // round 13: "Proxies", and how they are sorted (was a button of the card)
                    addRow(ROW_FASTEST, null); // always there, R142: it follows the checks as they answer
                }
                for (SharedConfig.ProxyInfo info : ordered) {
                    addRow(ROW_PROXY, info);
                }
                if (manual) {
                    addRow(ROW_ADD, null); // R141: by link or by hand, as My Proxies' Add Proxy
                }
                addRow(ordered.isEmpty() ? ROW_EMPTY : ROW_SHADOW, null);
            }
            unavailableShown = unavailableNow();
            if (unavailableShown > 0) {
                addRow(ROW_UNAVAILABLE, null); // round 16: with Remove List, below the proxies, as Telegram's Delete All
            }
            addRow(ROW_REMOVE, null);
            addRow(ROW_SHADOW, null);
        } else {
            unavailableShown = 0;
        }
        adapter.notifyDataSetChanged();
    }

    /** What the "Remove unavailable" row should say now: 0 (no row) while any of the list's proxies is being checked. */
    private int unavailableNow() {
        if (listId == null || members.isEmpty() || countPending() > 0) {
            return 0;
        }
        return ProxyListsController.unavailableIn(listId).size();
    }

    /**
     * Round 16: the "Remove unavailable" row follows the checks: it comes when they end with proxies to remove, goes when
     * checks start, and its count changes in place.
     */
    private void refreshUnavailable() {
        if (list == null) {
            return;
        }
        final int now = unavailableNow();
        if ((now > 0) != (unavailableShown > 0)) {
            rebuild(false); // the row comes or goes; the other rows keep their places
            return;
        }
        if (now != unavailableShown) {
            unavailableShown = now;
            listView.forAllChild(view -> {
                if (view instanceof TextSettingsCell && TAG_UNAVAILABLE.equals(view.getTag())) {
                    bindUnavailable((TextSettingsCell) view);
                }
            });
        }
    }

    private void bindUnavailable(TextSettingsCell cell) {
        cell.setTag(TAG_UNAVAILABLE);
        ThemeBind.textColor(cell.getTextView(), Theme.key_text_RedRegular);
        cell.setText(LocaleController.formatPluralString("ProxyListRemoveUnavailableRow", unavailableShown), true); // Remove List follows
    }

    /** Pinned proxies first, in the order they had (round 12: a pin keeps a proxy at the top of its list). */
    private static void pinnedFirst(List<SharedConfig.ProxyInfo> ordered) {
        final List<SharedConfig.ProxyInfo> pinned = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : ordered) {
            if (ProxyListsController.isPinned(info)) {
                pinned.add(info);
            }
        }
        if (pinned.isEmpty() || pinned.size() == ordered.size()) {
            return;
        }
        final List<SharedConfig.ProxyInfo> rest = new ArrayList<>(ordered.size() - pinned.size());
        for (SharedConfig.ProxyInfo info : ordered) {
            if (!ProxyListsController.isPinned(info)) {
                rest.add(info);
            }
        }
        ordered.clear();
        ordered.addAll(pinned);
        ordered.addAll(rest);
    }

    private void addRow(int kind, SharedConfig.ProxyInfo info) {
        rowKinds.add(kind);
        rowProxies.add(info);
    }

    private boolean isListOrder() {
        final Boolean listOrder = listId == null ? null : LIST_ORDER.get(listId);
        return listOrder != null && listOrder;
    }

    /**
     * A check finished: the proxy's row and the card follow at once, the order once all checks of this list are done (R21,
     * R203), unless every answer since the last sort was a "Check Now" (round 13: that row stays where the owner tapped it).
     */
    public void onProxyChecked(SharedConfig.ProxyInfo info) {
        listView.forAllChild(view -> {
            if (view instanceof ProxyRowCell && ((ProxyRowCell) view).getProxy() == info) {
                ((ProxyRowCell) view).updateStatus();
            }
        });
        refreshFastest();
        scheduleCountsUpdate();
        if (members.contains(info) && !ProxyCheckScheduler.getInstance().keepsOrder(info)) {
            orderStale = true;
        }
        if (orderStale && !ProxyCheckScheduler.getInstance().isChecking(members)) {
            scheduleResort();
        }
    }

    /** Checks started (rows coming on screen) or finished: the card follows within a quarter of a second. */
    private void scheduleCountsUpdate() {
        if (!countsUpdatePending) {
            countsUpdatePending = true;
            AndroidUtilities.runOnUIThread(updateCounts, 250);
        }
    }

    private void updateCardCounts() {
        countsUpdatePending = false;
        listView.forAllChild(view -> {
            if (view instanceof CardView) {
                ((CardView) view).updateCounts();
            }
        });
        refreshUnavailable(); // round 16: at most four times a second too
        if (list != null && !members.isEmpty() && countOnline() == 0 && countDone() == members.size()) {
            ProxyListsController.getInstance().updateEarly(list.id); // R195: nothing here works, its source may have new ones
        }
    }

    /** The card follows the list's state now, e.g. "Updating..." right after Update (R136). */
    public void refreshCard() {
        listView.forAllChild(view -> {
            if (view instanceof CardView) {
                ((CardView) view).update();
            }
        });
    }

    /**
     * The connection is up again, maybe through another proxy: the order follows (the proxy in use first, as My
     * Proxies does), once no check of the list runs and the list is still (R21, R137).
     */
    public void onConnected() {
        if (list != null && !isListOrder()) {
            scheduleResort();
        }
    }

    /**
     * Round 14: proxies started being checked (Test All, Check Now, an update, auto-switch): their rows say "Checking"
     * now, not when the answer comes, and the card counts them. The proxy in use may have failed: then the rows on screen
     * are asked whether they still work, before "Connect to the fastest" leads to one (REVIEW R200).
     */
    public void onChecksStarted() {
        ProxyCheckScheduler.getInstance().lookAgain(onScreen());
        updateProxyCells();
        scheduleCountsUpdate();
    }

    /** The screen is in front of the user again, after another one or with the app: its rows' results may be old by now. */
    public void onResume() {
        for (SharedConfig.ProxyInfo info : onScreen()) {
            ProxyCheckScheduler.getInstance().request(info, CheckQueue.Priority.VISIBLE, false);
        }
        updateProxyCells();
    }

    private List<SharedConfig.ProxyInfo> onScreen() {
        final List<SharedConfig.ProxyInfo> out = new ArrayList<>();
        if (listView.isAttachedToWindow()) {
            listView.forAllChild(view -> {
                if (view instanceof ProxyRowCell) {
                    out.add(((ProxyRowCell) view).getProxy());
                }
            });
        }
        return out;
    }

    /** The current proxy or the connection changed. */
    public void updateProxyCells() {
        listView.forAllChild(view -> {
            if (view instanceof ProxyRowCell) {
                ((ProxyRowCell) view).updateStatus();
            }
        });
        refreshFastest();
        scheduleCountsUpdate(); // round 16: the chosen proxy is never counted by "Remove unavailable"
    }

    /**
     * The selection mode started, ended or changed (round 13): the rows' checkboxes follow, those on screen animated.
     * A notify with a payload, not a walk over the children: a row RecyclerView keeps just off screen comes back
     * without a bind, and would show the state it had.
     */
    public void updateSelection() {
        if (!rowKinds.isEmpty()) {
            adapter.notifyItemRangeChanged(0, rowKinds.size(), PAYLOAD_SELECTION);
        }
    }

    /**
     * R142: "Connect to the fastest" follows the checks as they answer, in place. Rebinding it with notifyItemChanged
     * ran a change animation (two views cross-fading) at every check result and connection change.
     */
    private void refreshFastest() {
        listView.forAllChild(view -> {
            if (view instanceof TextSettingsCell && TAG_FASTEST.equals(view.getTag())) {
                bindFastest((TextSettingsCell) view);
            }
        });
    }

    /**
     * The fastest proxy that answered so far (even while the rest are still checked): its ping, and whether it is the
     * one in use, connected or still connecting. Before any answer, "Checking..." (or "No answer" once all failed).
     */
    private void bindFastest(TextSettingsCell cell) {
        cell.setTag(TAG_FASTEST);
        final SharedConfig.ProxyInfo best = ProxyCheckScheduler.getInstance().fastestOf(members);
        final int textRes;
        final String value;
        final int colorKey;
        if (best == null) {
            textRes = R.string.ProxyListConnectFastest;
            value = getString(countPending() > 0 ? R.string.Checking : countDone() == 0 ? R.string.ProxyListNotTested : R.string.ProxyListNoAnswer);
            colorKey = Theme.key_windowBackgroundWhiteGrayText2;
        } else if (best == SharedConfig.currentProxy && SharedConfig.isProxyEnabled()) {
            final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
            final boolean connected = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
            textRes = connected ? R.string.ProxyListConnectedFastest : R.string.ProxyListConnectingFastest;
            value = LocaleController.formatString(R.string.ProxyListPingMs, best.ping);
            colorKey = connected ? Theme.key_windowBackgroundWhiteBlueText6 : Theme.key_windowBackgroundWhiteGrayText2;
        } else {
            textRes = R.string.ProxyListConnectFastest;
            value = LocaleController.formatString(R.string.ProxyListPingMs, best.ping);
            colorKey = Theme.key_windowBackgroundWhiteBlueText4;
        }
        ThemeBind.textColor(cell.getTextView(), colorKey);
        // The value follows the title: grey with nothing to tap yet or while connecting, else Telegram's value blue.
        ThemeBind.textColor(cell.getValueTextView(), colorKey == Theme.key_windowBackgroundWhiteGrayText2
                ? Theme.key_windowBackgroundWhiteGrayText2 : Theme.key_windowBackgroundWhiteValueText);
        cell.setTextAndValue(getString(textRes), value, true);
    }

    private void scheduleResort() {
        if (!ProxyCheckScheduler.getInstance().isChecking(members) && listView.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
            resortPending = false;
            rebuild(true);
        } else {
            resortPending = true;
        }
    }

    private void testAll() {
        if (!members.isEmpty()) {
            ProxyCheckScheduler.getInstance().recheck(new ArrayList<>(members), onScreen());
            scheduleCountsUpdate();
        }
    }

    /** Not those that answer a question or two and fall silent (REVIEW R263): their rows say Unstable. */
    private int countOnline() {
        int online = 0;
        for (SharedConfig.ProxyInfo info : members) {
            if (info.available && !ProxyCheckScheduler.getInstance().isWeak(info)) {
                online++;
            }
        }
        return online;
    }

    /** Proxies with a result that are not being checked now: a stored check, or an answer since the app started. */
    private int countDone() {
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        int done = 0;
        for (SharedConfig.ProxyInfo info : members) {
            if (scheduler.isPending(info)) {
                continue;
            }
            final ListsState.ProxyMeta meta = ProxyListsStore.meta(ProxyListsStore.identity(info.settings), false);
            if (scheduler.resultCount(info) > 0 || (meta != null && meta.lastCheckAt > 0)) {
                done++;
            }
        }
        return done;
    }

    private int countPending() {
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        int pending = 0;
        for (SharedConfig.ProxyInfo info : members) {
            if (scheduler.isPending(info)) {
                pending++;
            }
        }
        return pending;
    }

    // ------------------------------------------------------------------ actions of the card

    /** SPEC §5.7: only an open list with a public URL is shared by its link; never a personal or private one. */
    public static boolean canShareLink(ListsState.ListInfo l) {
        return ProxyListsController.canShareListReference(l);
    }

    /**
     * The list's link (SPEC §3), with its name, for others to add the same list: Telegram's proxy link that starts with
     * the list and carries one of its proxies, https://t.me/proxy?list=…&name=…&server=… (REVIEW R177), made when it is
     * shared, so that it carries a proxy that answered then. Null if the list may not be shared by its address.
     */
    public static String listLink(ListsState.ListInfo l) {
        return ProxyListsController.listShareLink(l);
    }

    /** Share: the list's link when it may be shared, and the proxies that answered their last check. */
    public static void share(BaseFragment fragment, View anchor, ListsState.ListInfo l) {
        if (fragment == null || fragment.getParentActivity() == null || l == null) {
            return;
        }
        final List<SharedConfig.ProxyInfo> working = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : ProxyListsController.members(l.id)) {
            if (info.available && !ProxyCheckScheduler.getInstance().isWeak(info)) {
                working.add(info);
            }
        }
        final boolean link = canShareLink(l) && listLink(l) != null;
        if (!link) {
            shareWorking(fragment, l, working);
            return;
        }
        ItemOptions.makeOptions(fragment, anchor)
                .add(R.drawable.msg_link, getString(R.string.ProxyListShareLink), () -> {
                    final String text = listLink(l); // now: it carries a proxy that answered by the time of the tap
                    if (text != null) {
                        shareText(fragment, text, getString(R.string.ShareLink));
                    }
                })
                .addIf(!working.isEmpty(), R.drawable.msg_share, LocaleController.formatString(R.string.ProxyListShareWorking, working.size()),
                        () -> shareWorking(fragment, l, working))
                .show();
    }

    private static void shareWorking(BaseFragment fragment, ListsState.ListInfo l, List<SharedConfig.ProxyInfo> working) {
        if (working.isEmpty()) {
            BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.ProxyListNoneWorking)).show();
            return;
        }
        final StringBuilder links = new StringBuilder();
        for (SharedConfig.ProxyInfo info : working) {
            if (links.length() > 0) {
                links.append("\n\n");
            }
            links.append(ProxyListsController.shareLink(info, l.id)); // M5: with list= when the list may be shared
        }
        shareText(fragment, links.toString(), getString(R.string.ShareLinks));
    }

    private static void shareText(BaseFragment fragment, String text, String title) {
        final Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, text);
        final Intent chooser = Intent.createChooser(shareIntent, title);
        chooser.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        fragment.getParentActivity().startActivity(chooser);
    }

    /** Sort: by speed (the default) or the list's own order; the current one is checked. */
    private void showSortMenu(View anchor) {
        if (listId == null) {
            return;
        }
        final boolean listOrder = isListOrder();
        ItemOptions.makeOptions(fragment, anchor)
                .addChecked(!listOrder, R.drawable.msg_speed, getString(R.string.ProxyListSortSpeed), () -> setListOrder(false))
                .addChecked(listOrder, R.drawable.msg_list, getString(R.string.ProxyListSortListOrder), () -> setListOrder(true))
                .show();
    }

    private void setListOrder(boolean listOrder) {
        if (listId == null || listOrder == isListOrder()) {
            return;
        }
        LIST_ORDER.put(listId, listOrder);
        resortPending = false;
        rebuild(true); // the user asked for it: now, even while checks run
    }

    // ------------------------------------------------------------------ texts

    /** "5 min ago", "2 h ago"; "just now" within the first minute. */
    static String agoText(ListsState.ListInfo l) {
        final long minutes = Math.max(0, (System.currentTimeMillis() - l.lastUpdatedAt) / 60_000);
        if (minutes < 1) {
            return getString(R.string.ProxyListJustNow);
        } else if (minutes < 60) {
            return LocaleController.formatString(R.string.ProxyListUpdatedMinutes, (int) minutes);
        } else if (minutes < 48 * 60) {
            return LocaleController.formatString(R.string.ProxyListUpdatedHours, (int) (minutes / 60));
        }
        return LocaleController.formatString(R.string.ProxyListUpdatedDays, (int) (minutes / (24 * 60)));
    }

    /** "updated 5 min ago", after the list's host on its card. */
    static String updatedText(ListsState.ListInfo l) {
        final long minutes = Math.max(0, (System.currentTimeMillis() - l.lastUpdatedAt) / 60_000);
        final String ago;
        if (minutes < 1) {
            return getString(R.string.ProxyListCardUpdatedJustNow); // in the middle of the line: "updated just now" (R135)
        } else if (minutes < 60) {
            ago = LocaleController.formatString(R.string.ProxyListUpdatedMinutes, (int) minutes);
        } else if (minutes < 48 * 60) {
            ago = LocaleController.formatString(R.string.ProxyListUpdatedHours, (int) (minutes / 60));
        } else {
            ago = LocaleController.formatString(R.string.ProxyListUpdatedDays, (int) (minutes / (24 * 60)));
        }
        return LocaleController.formatString(R.string.ProxyListCardUpdated, ago);
    }

    /** The paint of the bubble tabs' titles (ViewPagerFixed.TabsView: 14dp, bold), to measure a list's name with. */
    private static TextPaint tabPaint;
    /** A tab is as wide as its title, and a list's name can be 64 characters: longer names give way at the end. */
    private static final int TAB_TITLE_MAX_DP = 160;

    /**
     * A tab's title: the list's name and how many proxies it holds, the count in a small pill (R125). A long name is
     * shortened (R139): ViewPagerFixed sizes a tab by its whole title but draws at most 400dp of it, so a long name
     * made a tab wider than the screen, with the highlight wider than its text.
     */
    public static CharSequence tabTitle(String title, int count) {
        if (tabPaint == null) {
            tabPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tabPaint.setTypeface(AndroidUtilities.bold());
        }
        tabPaint.setTextSize(dp(14));
        final CharSequence name = TextUtils.ellipsize(title == null ? "" : title, tabPaint, dp(TAB_TITLE_MAX_DP), TextUtils.TruncateAt.END);
        // Round 15: the count after the name on the tab's own side, whatever the name's script. A Persian name in an
        // English UI made the whole title right to left, the count before the name, and an English name in an Arabic UI
        // the other way (emulator run 49401630211). The name is isolated in the UI's direction (BidiFormatter: marks,
        // and an embedding when its script runs the other way): the count's digits do not join an Arabic or Persian
        // name (Unicode bidi rule W2), and a shortened name's "…" stays at its own end. With marks alone the "…" of a
        // Persian name stood at its start, by the count (emulator run 49451960881).
        final SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(BidiFormatter.getInstance(LocaleController.isRTL).unicodeWrap(name));
        final int start = sb.length();
        sb.append(" ").append(String.valueOf(count));
        sb.setSpan(new CountSpan(count), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    /** The count after a tab's name, in the tab's own text color (active or not). */
    private static final class CountSpan extends ReplacementSpan {
        private final String text;
        private final TextPaint countPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        CountSpan(int count) {
            text = String.valueOf(count);
            countPaint.setTextSize(dp(11.5f));
            countPaint.setTypeface(AndroidUtilities.bold());
        }

        private float pillWidth() {
            return Math.max(dp(18), countPaint.measureText(text) + dp(10));
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence s, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) {
                paint.getFontMetricsInt(fm);
            }
            return (int) Math.ceil(dp(6) + pillWidth());
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence s, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
            final int color = paint.getColor();
            final float cy = (top + bottom) / 2f;
            final float h = dp(17);
            rect.set(x + dp(6), cy - h / 2f, x + dp(6) + pillWidth(), cy + h / 2f);
            pillPaint.setColor(Theme.multAlpha(color, .14f));
            canvas.drawRoundRect(rect, h / 2f, h / 2f, pillPaint);
            countPaint.setColor(color);
            final Paint.FontMetrics m = countPaint.getFontMetrics();
            canvas.drawText(text, rect.centerX() - countPaint.measureText(text) / 2f, cy - (m.ascent + m.descent) / 2f, countPaint);
        }
    }

    /** The first letter of a list's name, or its first emoji, for its avatar. */
    static String firstSymbol(String title) {
        final String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            return "";
        }
        final ArrayList<Emoji.EmojiSpanRange> ranges = Emoji.parseEmojis(t);
        if (ranges != null && !ranges.isEmpty() && ranges.get(0).start == 0) {
            return t.substring(0, ranges.get(0).end);
        }
        return t.substring(0, t.offsetByCodePoints(0, 1)).toUpperCase();
    }

    // ------------------------------------------------------------------ the card

    /**
     * Round 13 (the owner: "Sort out of the buttons, into the list, minimal"): the proxies' section starts with its
     * name and a small pill saying how they are sorted, which opens the choice (the pill of Telegram's own gift lists,
     * ResaleGiftsFragment.Filter).
     */
    private final class SortHeader extends FrameLayout implements Theme.Colorable {
        private final TextView title;
        private final TextView pill;

        SortHeader(Context context) {
            super(context);
            title = new TextView(context);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            title.setTypeface(AndroidUtilities.bold());
            title.setSingleLine(true);
            title.setText(getString(R.string.ProxyListProxies));
            addView(title, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 21, 0, 21, 0));
            pill = new TextView(context);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            pill.setTypeface(AndroidUtilities.bold());
            pill.setSingleLine(true);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(11), 0, dp(11), 0);
            pill.setOnClickListener(ProxyListPage.this::showSortMenu);
            ScaleStateListAnimator.apply(pill); // pressed, it shrinks a little, as Telegram's pill does
            addView(pill, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 26,
                    (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 14, 0, 14, 0));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(44), MeasureSpec.EXACTLY));
        }

        void update() {
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            final int color = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            final String value = getString(isListOrder() ? R.string.ProxyListSortListOrder : R.string.ProxyListSortSpeed);
            final SpannableStringBuilder text = new SpannableStringBuilder(value).append(" v");
            final ColoredImageSpan arrows = new ColoredImageSpan(R.drawable.arrows_select);
            arrows.spaceScaleX = 0.8f;
            arrows.translate(0, dp(1));
            text.setSpan(arrows, text.length() - 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pill.setText(text);
            pill.setTextColor(color);
            pill.setBackground(Theme.createRadSelectorDrawable(Theme.multAlpha(color, .08f), Theme.multAlpha(color, .15f), 13, 13));
            pill.setContentDescription(getString(R.string.ProxyListSort) + ": " + value);
        }

        @Override
        public void updateColors() {
            update();
        }
    }

    /** The list's card, in the manner of a profile's header: avatar, name, counts, source, then its actions. */
    private final class CardView extends LinearLayout implements Theme.Colorable {
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final View avatarView;
        private final TextView titleView;
        private final TextView statsView;
        private final SourceLine sourceView;
        /** M5 (SPEC §7.2-§7.4): the list's channel, "Curated by @X" once verified, else "via @X"; gone without one. */
        private final TextView curatorView;
        private final ProgressLine progressView;
        private final LinearLayout buttons;
        private final TextView updateButton;
        private final TextView testAllButton;
        private final TextView editButton;
        /** Round 13: Share is a small icon at the card's corner, by the name (it was a button of the row below). */
        private final ImageView shareIcon;

        CardView(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(dp(16), dp(16), dp(16), dp(14));

            final LinearLayout header = new LinearLayout(context);
            header.setOrientation(HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            avatarDrawable.setTextSize(dp(22));
            avatarView = new View(context) {
                @Override
                protected void onDraw(@NonNull Canvas canvas) {
                    avatarDrawable.setBounds(0, 0, getWidth(), getHeight());
                    avatarDrawable.draw(canvas);
                }
            };
            avatarView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

            final LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(VERTICAL);

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT)); // its end margin: setTitleRoom

            statsView = new TextView(context);
            statsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            statsView.setSingleLine(true);
            statsView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(statsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            sourceView = new SourceLine(context);
            sourceView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            sourceView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(sourceView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            curatorView = new TextView(context);
            curatorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            curatorView.setSingleLine(true);
            curatorView.setEllipsize(TextUtils.TruncateAt.END);
            curatorView.setVisibility(GONE);
            texts.addView(curatorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            final int textGravity = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;
            titleView.setGravity(textGravity);
            statsView.setGravity(textGravity);
            sourceView.setGravity(textGravity);
            curatorView.setGravity(textGravity);
            shareIcon = new ImageView(context);
            shareIcon.setScaleType(ImageView.ScaleType.CENTER);
            shareIcon.setImageResource(R.drawable.msg_share);
            shareIcon.setContentDescription(getString(R.string.ProxyListShareShort));
            shareIcon.setOnClickListener(v -> share(fragment, v, list));
            // Over the corner of the texts, level with the name and reaching into the card's padding: only the name
            // gives way to it, and the host line keeps its whole width (R136; emulator run 49300742735: beside the
            // texts, the icon took "github" off "…githubusercontent.com"). Its ripple may draw into the padding.
            final FrameLayout textsFrame = new FrameLayout(context);
            textsFrame.setClipChildren(false);
            textsFrame.addView(texts, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            textsFrame.addView(shareIcon, LayoutHelper.createFrame(40, 40, Gravity.TOP | (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT),
                    LocaleController.isRTL ? -8 : 0, -8, LocaleController.isRTL ? 0 : -8, 0));
            header.setClipChildren(false);
            setClipChildren(false);
            setClipToPadding(false);
            if (LocaleController.isRTL) {
                header.addView(textsFrame, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 14, 0));
                header.addView(avatarView, LayoutHelper.createLinear(56, 56));
            } else {
                header.addView(avatarView, LayoutHelper.createLinear(56, 56));
                header.addView(textsFrame, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 14, 0, 0, 0));
            }

            progressView = new ProgressLine(context);
            addView(progressView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 3, 0, 12, 0, 0));

            buttons = new LinearLayout(context);
            buttons.setOrientation(HORIZONTAL);
            addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 9, 0, 0));
            updateButton = button(context, v -> {
                if (listId != null) {
                    ProxyListsController.updateNow(listId);
                    update(); // "Updating..." until the result comes (R136)
                }
            });
            // Round 13: every proxy of the list checked again now (the owner: "Test all, in place of Sort"). Always
            // there: a proxy already being checked is not checked twice (CheckQueue), the others go again.
            testAllButton = button(context, v -> {
                testAll();
            });
            editButton = button(context, v -> {
                if (listId != null) {
                    fragment.presentFragment(new ProxyListSettingsActivity(listId)); // R140
                }
            });
        }

        private TextView button(Context context, View.OnClickListener listener) {
            final TextView b = new TextView(context);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            b.setTypeface(AndroidUtilities.bold());
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setPadding(dp(4), dp(9), dp(4), dp(8));
            b.setCompoundDrawablePadding(dp(4));
            b.setOnClickListener(listener);
            return b;
        }

        private void setButton(TextView b, int icon, String text) {
            final int color = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            final Drawable d = ContextCompat.getDrawable(getContext(), icon);
            if (d != null) {
                final Drawable tinted = d.mutate();
                tinted.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
                b.setCompoundDrawablesWithIntrinsicBounds(null, tinted, null, null);
            }
            b.setText(text);
            b.setTextColor(color);
            b.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(12), Theme.multAlpha(color, .09f), Theme.multAlpha(color, .2f)));
        }

        /** Counts, progress and texts of the bound list. */
        void update() {
            if (list == null) {
                return;
            }
            final String title = ProxyListsController.displayTitle(list);
            avatarDrawable.setInfo(Math.abs((long) list.id.hashCode()), null, null, firstSymbol(title));
            avatarView.invalidate();
            titleView.setText(title);
            ThemeBind.textColor(titleView, Theme.key_windowBackgroundWhiteBlackText);
            updateCounts();

            final String error = ProxyListsController.lastErrorText(list);
            final boolean url = "url".equals(list.sourceType);
            final boolean updating = url && ProxyListsController.getInstance().isUpdating(list.id);
            if (updating) {
                sourceView.setPlain(getString(R.string.Updating));
                ThemeBind.textColor(sourceView, Theme.key_windowBackgroundWhiteBlueText4);
            } else if (error != null) {
                sourceView.setPlain(error);
                ThemeBind.textColor(sourceView, Theme.key_text_RedRegular);
            } else if (url) {
                sourceView.setSource(ProxyListsController.hostOf(list.sourceValue), list.lastUpdatedAt > 0 ? " · " + updatedText(list) : "");
                ThemeBind.textColor(sourceView, Theme.key_windowBackgroundWhiteGrayText2);
            } else {
                sourceView.setPlain(getString(R.string.ProxyListOwnList));
                ThemeBind.textColor(sourceView, Theme.key_windowBackgroundWhiteGrayText2);
            }

            updateCurator();

            final ArrayList<TextView> order = new ArrayList<>();
            if (url) {
                setButton(updateButton, R.drawable.msg_retry, getString(R.string.ProxyListUpdateShort));
                final boolean asked = ProxyListsController.getInstance().isUserUpdating(list.id); // a background one gives way (R196)
                updateButton.setEnabled(!asked);
                updateButton.setAlpha(asked ? .5f : 1f);
                order.add(updateButton);
            }
            if (!members.isEmpty()) { // nothing to test yet: the hint under the card says how to fill it
                setButton(testAllButton, R.drawable.msg_speed, getString(R.string.ProxyListTestAll));
                order.add(testAllButton);
            }
            final boolean shareable = !members.isEmpty() || canShareLink(list);
            shareIcon.setVisibility(shareable ? VISIBLE : GONE);
            setTitleRoom(shareable);
            shareIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            shareIcon.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
            setButton(editButton, R.drawable.msg_edit, getString(R.string.Edit));
            editButton.setContentDescription(getString(R.string.ProxyListEditList));
            order.add(editButton);
            buttons.setVisibility(order.isEmpty() ? GONE : VISIBLE);
            if (LocaleController.isRTL) {
                Collections.reverse(order); // this screen mirrors itself, as Telegram's own cells do
            }
            buttons.removeAllViews();
            for (int i = 0; i < order.size(); i++) {
                buttons.addView(order.get(i), LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 8, 0, 0, 0));
            }
            scheduleAgeTick(); // by this list's age (the card may show another list now)
        }

        @Override
        public void updateColors() {
            update(); // the buttons' tints and the avatar's colors come from the theme
            progressView.invalidate();
        }

        /**
         * M5 (SPEC §7.2 to §7.4): the channel the list names. Once a check (with a logged-in account) found that the
         * channel confirms the list, "Curated by @X" with a check, in blue, and a tap opens the channel. Until then, and
         * always before login, a plain grey "via @X": a claim the list makes, with nothing to tap.
         */
        private void updateCurator() {
            final CuratorCheck.Shown shown = CuratorCheck.shown(list);
            if (shown == CuratorCheck.Shown.NONE) {
                curatorView.setVisibility(GONE);
                curatorView.setOnClickListener(null);
                curatorView.setClickable(false);
                return;
            }
            final String channel = list.providerChannel;
            curatorView.setVisibility(VISIBLE);
            if (shown == CuratorCheck.Shown.VERIFIED) {
                final SpannableStringBuilder text = new SpannableStringBuilder(LocaleController.formatString(R.string.ProxyListCuratedBy, channel));
                text.append(" v");
                final ColoredImageSpan check = new ColoredImageSpan(R.drawable.msg_check_s);
                check.translate(0, dp(1));
                text.setSpan(check, text.length() - 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                curatorView.setText(text);
                curatorView.setContentDescription(LocaleController.formatString(R.string.ProxyListCuratedByVerified, channel));
                ThemeBind.textColor(curatorView, Theme.key_windowBackgroundWhiteBlueText4);
                curatorView.setOnClickListener(v -> MessagesController.getInstance(UserConfig.selectedAccount).openByUserName(channel, fragment, 1));
            } else {
                curatorView.setText(LocaleController.formatString(R.string.ProxyListVia, channel));
                curatorView.setContentDescription(null);
                ThemeBind.textColor(curatorView, Theme.key_windowBackgroundWhiteGrayText2);
                curatorView.setOnClickListener(null);
                curatorView.setClickable(false);
            }
        }

        /** The name ends before the Share icon while it shows (30dp: its 24dp glyph and a gap); else it takes the line. */
        private void setTitleRoom(boolean room) {
            final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) titleView.getLayoutParams();
            final int end = room ? dp(30) : 0;
            if ((LocaleController.isRTL ? lp.leftMargin : lp.rightMargin) != end) {
                if (LocaleController.isRTL) {
                    lp.leftMargin = end;
                } else {
                    lp.rightMargin = end;
                }
                titleView.setLayoutParams(lp);
            }
        }

        /**
         * Round 15: "updated 5 min ago" moves on while the screen stays open. It was set only when the card was bound
         * or an update began or ended, so "updated just now" stayed for as long as one looked at it.
         */
        private final Runnable ageTick = () -> {
            updateAge();
            scheduleAgeTick();
        };

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            scheduleAgeTick();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            AndroidUtilities.cancelRunOnUIThread(ageTick);
        }

        /** At the list's next whole minute of age, when the text may change ("5 min" to "6 min", "59 min" to "1 h"). */
        private void scheduleAgeTick() {
            AndroidUtilities.cancelRunOnUIThread(ageTick);
            if (list == null || list.lastUpdatedAt <= 0 || !isAttachedToWindow()) {
                return;
            }
            final long age = Math.max(0, System.currentTimeMillis() - list.lastUpdatedAt);
            AndroidUtilities.runOnUIThread(ageTick, 60_000L - age % 60_000L + 250);
        }

        /** The source line's age, when it shows one (not "Updating..." or an error) and its text would change. */
        private void updateAge() {
            if (list == null || sourceView.host == null || list.lastUpdatedAt <= 0) {
                return;
            }
            final String suffix = " \u00b7 " + updatedText(list);
            if (!suffix.equals(sourceView.suffix)) {
                sourceView.setSource(sourceView.host, suffix);
            }
        }

        /** How many proxies answered, or how far the checks are; cheap enough for every check result. */
        void updateCounts() {
            if (list == null) {
                return;
            }
            final int count = members.size();
            final int pending = countPending();
            // R181: "how far the checks are" counts proxies that have a result, not every proxy that is not being
            // checked: a proxy nobody asked for (a list added right after a sweep) read as done, "Checking… 94/100".
            final int done = pending > 0 ? countDone() : count;
            if (pending > 0) {
                statsView.setText(LocaleController.formatString(R.string.ProxyListCheckingOf, done, count));
                ThemeBind.textColor(statsView, Theme.key_windowBackgroundWhiteBlueText4);
            } else {
                final String proxies = LocaleController.formatPluralString("ProxyListProxyCount", count);
                statsView.setText(countOnline() == 0 && countDone() == 0 ? proxies // none was asked yet (R258): that is not "0 online"
                        : proxies + " · " + LocaleController.formatString(R.string.ProxyListOnline, countOnline()));
                ThemeBind.textColor(statsView, Theme.key_windowBackgroundWhiteGrayText2);
            }
            progressView.set(count == 0 ? 0f : done / (float) count, pending > 0);
        }
    }

    /**
     * The card's source line. A host and when the list was updated stay on one line: a long host gives way at its
     * start ("…githubusercontent.com · updated 1 min ago"), so the time is never cut and no word is left alone on a
     * second line, as "ago" was (R136). Other texts (an error, "Your own list") take up to two lines.
     */
    private static final class SourceLine extends TextView {
        private String host;
        private String suffix;

        SourceLine(Context context) {
            super(context);
        }

        void setSource(String host, String suffix) {
            this.host = host == null ? "" : host;
            this.suffix = suffix == null ? "" : suffix;
            setSingleLine(true);
            setText(this.host + this.suffix); // fitted to the width in onMeasure
            requestLayout();
        }

        void setPlain(CharSequence text) {
            host = null;
            suffix = null;
            setSingleLine(false);
            setMaxLines(2);
            setText(text);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (host != null && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                // 1dp to spare, so the text view's own ellipsis never takes the end of the time instead
                final int available = MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight() - AndroidUtilities.dp(1);
                final TextPaint paint = getPaint();
                CharSequence text = host + suffix;
                if (available > 0 && paint.measureText(host + suffix) > available) {
                    final float hostRoom = Math.max(0, available - paint.measureText(suffix));
                    String cut = TextUtils.ellipsize(host, paint, hostRoom, TextUtils.TruncateAt.START).toString();
                    if (cut.length() > 1 && cut.charAt(0) == '…' && cut.charAt(1) == '.') {
                        cut = '…' + cut.substring(2); // cut at a dot: "…githubusercontent.com", not "….github…" (R136)
                    }
                    text = cut + suffix;
                }
                if (!TextUtils.equals(text, getText())) {
                    setText(text);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    /** A thin line under the card's texts that fills as the list's proxies are checked. */
    private static final class ProgressLine extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float progress;
        private boolean shown;

        ProgressLine(Context context) {
            super(context);
            setAlpha(0f);
        }

        void set(float value, boolean show) {
            progress = value;
            if (shown != show) {
                shown = show;
                animate().cancel();
                animate().alpha(show ? 1f : 0f).setDuration(220).start();
            }
            invalidate();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final int color = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            final float r = getHeight() / 2f;
            paint.setColor(Theme.multAlpha(color, .15f));
            rect.set(0, 0, getWidth(), getHeight());
            canvas.drawRoundRect(rect, r, r, paint);
            paint.setColor(color);
            final float w = getWidth() * Math.max(0f, Math.min(1f, progress));
            if (LocaleController.isRTL) {
                rect.set(getWidth() - w, 0, getWidth(), getHeight());
            } else {
                rect.set(0, 0, w, getHeight());
            }
            canvas.drawRoundRect(rect, r, r, paint);
        }
    }

    // ------------------------------------------------------------------ rows

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        ListAdapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            final int kind = holder.getItemViewType();
            if (kind == ROW_FASTEST) {
                return ProxyCheckScheduler.getInstance().fastestOf(members) != null; // nothing to connect to before an answer
            }
            return kind == ROW_PROXY || kind == ROW_REMOVE || kind == ROW_ADD || kind == ROW_UNAVAILABLE; // the header's pill takes its own taps
        }

        @Override
        public int getItemCount() {
            return rowKinds.size();
        }

        @Override
        public int getItemViewType(int position) {
            return rowKinds.get(position);
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final View view;
            switch (viewType) {
                case ROW_CARD:
                    view = new CardView(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case ROW_PROXY:
                    view = new ProxyRowCell(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case ROW_EMPTY:
                    view = new TextInfoPrivacyCell(context);
                    break;
                case ROW_SHADOW:
                    view = new ShadowSectionCell(context);
                    break;
                case ROW_HEADER:
                    view = new SortHeader(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case ROW_FASTEST:
                case ROW_REMOVE:
                case ROW_ADD:
                case ROW_UNAVAILABLE:
                default:
                    view = new ProxyRowMenu.MenuRowCell(context); // a menu lifts it as a rounded card
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        @SuppressWarnings("rawtypes") // the adapter is raw (RecyclerListView.SelectionAdapter), as the screen's own
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List payloads) {
            if (payloads.isEmpty() || !onlySelection(payloads)) {
                onBindViewHolder(holder, position);
                return;
            }
            if (holder.itemView instanceof ProxyRowCell) {
                final ProxyRowCell cell = (ProxyRowCell) holder.itemView;
                final boolean animated = cell.isAttachedToWindow(); // a row coming back from off screen: at once
                final boolean selecting = delegate.isSelecting(listId);
                cell.setSelectionEnabled(selecting, animated);
                cell.setItemSelected(selecting && delegate.isSelected(cell.getProxy()), animated);
            }
        }

        @SuppressWarnings("rawtypes")
        private boolean onlySelection(List payloads) {
            for (int i = 0; i < payloads.size(); i++) {
                if (!PAYLOAD_SELECTION.equals(payloads.get(i))) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            switch (rowKinds.get(position)) {
                case ROW_CARD:
                    ((CardView) holder.itemView).update();
                    break;
                case ROW_FASTEST:
                    bindFastest((TextSettingsCell) holder.itemView);
                    break;
                case ROW_ADD: {
                    final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                    cell.setTag(null);
                    ThemeBind.textColor(cell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
                    cell.setText(getString(R.string.AddProxy), false);
                    break;
                }
                case ROW_PROXY: {
                    final SharedConfig.ProxyInfo info = rowProxies.get(position);
                    if (ProxyCheckScheduler.getInstance().request(info, CheckQueue.Priority.VISIBLE, false)) { // a row on screen
                        scheduleCountsUpdate(); // the card counts it as being checked too (run 48178592020)
                    }
                    final boolean divider = position + 1 < rowKinds.size() && (rowKinds.get(position + 1) == ROW_PROXY || rowKinds.get(position + 1) == ROW_ADD);
                    final ProxyRowCell cell = (ProxyRowCell) holder.itemView;
                    cell.setProxy(info, ProxyListsController.displayName(info, listId), ProxyListsController.isPinned(info), divider);
                    final boolean selecting = delegate.isSelecting(listId);
                    cell.setSelectionEnabled(selecting, false);
                    cell.setItemSelected(selecting && delegate.isSelected(info), false);
                    break;
                }
                case ROW_HEADER:
                    ((SortHeader) holder.itemView).update();
                    break;
                case ROW_EMPTY:
                    ((TextInfoPrivacyCell) holder.itemView).setText(getString(ProxyListsController.isManual(list) ? R.string.ProxyListEmptyManual : R.string.ProxyListEmptyUrl));
                    break;
                case ROW_REMOVE: {
                    final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                    cell.setTag(null);
                    ThemeBind.textColor(cell.getTextView(), Theme.key_text_RedRegular);
                    cell.setText(getString(R.string.ProxyListRemoveButton), false);
                    break;
                }
                case ROW_UNAVAILABLE:
                    bindUnavailable((TextSettingsCell) holder.itemView);
                    break;
            }
        }
    }
}
