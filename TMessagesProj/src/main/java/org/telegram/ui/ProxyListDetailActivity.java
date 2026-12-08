package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ProxyRowCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ProxyRowMenu;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Proxy Lists (M4, PLAN §3.3): one list. Where it comes from, when it was updated, how many proxies answer; the
 * fastest; every proxy, in the list's order or by speed; Update now, Share working proxies, Remove list.
 * Rows are re-sorted only when no check runs and the list is still (R21).
 */
public class ProxyListDetailActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ROW_SHADOW = 0, ROW_HEADER = 1, ROW_SOURCE = 2, ROW_UPDATED = 3, ROW_ONLINE = 4,
            ROW_ERROR = 5, ROW_FASTEST = 6, ROW_SORT = 7, ROW_PROXY = 8, ROW_UPDATE_NOW = 9, ROW_SHARE = 10,
            ROW_REMOVE = 11;
    private static final int VIEW_TYPE_SHADOW = 0, VIEW_TYPE_HEADER = 1, VIEW_TYPE_TEXT = 2, VIEW_TYPE_INFO = 3,
            VIEW_TYPE_PROXY = 4;

    private static final class Row {
        final int kind;
        final SharedConfig.ProxyInfo proxy;

        Row(int kind, SharedConfig.ProxyInfo proxy) {
            this.kind = kind;
            this.proxy = proxy;
        }
    }

    private final String listId;
    private ListsState.ListInfo list;
    private final ArrayList<Row> rows = new ArrayList<>();
    private List<SharedConfig.ProxyInfo> members = new ArrayList<>();
    private SharedConfig.ProxyInfo fastest;
    private int online;
    private boolean sortBySpeed;
    private boolean resortPending;

    private RecyclerListView listView;
    private ListAdapter adapter;

    public ProxyListDetailActivity(String listId) {
        this.listId = listId;
    }

    @Override
    public boolean onFragmentCreate() {
        list = ProxyListsStore.get().list(listId);
        if (list == null) {
            return false;
        }
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyListsUpdated);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyChangedByRotation);
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.didUpdateConnectionState);
        rebuild();
        ProxyCheckScheduler.getInstance().requestSweep(members); // at most once per 10 minutes (§5.4)
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyListsUpdated);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyChangedByRotation);
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.didUpdateConnectionState);
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonDrawable(new BackDrawable(false));
        simpleActionBar.setTitle(ProxyListsController.displayTitle(list));
        if (parentLayout != null && parentLayout.isLayersLayout()) {
            simpleActionBar.setOccupyStatusBar(false);
        }
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        fragmentView = new FrameLayout(context);
        listView = new RecyclerListView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        listView.setVerticalScrollBarEnabled(false);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(adapter = new ListAdapter(context));
        ((FrameLayout) fragmentView).addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP | Gravity.LEFT));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && resortPending) {
                    scheduleResort();
                }
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= rows.size() || rows.get(position).kind != ROW_PROXY) {
                return false;
            }
            final SharedConfig.ProxyInfo info = rows.get(position).proxy;
            ProxyRowMenu.show(this, view, info, listId, () -> {
                if (SharedConfig.proxyList.contains(info)) {
                    connectTo(info);
                }
            });
            return true;
        });
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) {
                return;
            }
            final Row row = rows.get(position);
            switch (row.kind) {
                case ROW_FASTEST:
                case ROW_PROXY:
                    if (row.proxy != null && SharedConfig.proxyList.contains(row.proxy)) {
                        connectTo(row.proxy);
                    }
                    break;
                case ROW_SORT:
                    sortBySpeed = !sortBySpeed;
                    rebuild();
                    break;
                case ROW_UPDATE_NOW:
                    ProxyListsController.updateNow(listId);
                    break;
                case ROW_SHARE:
                    shareWorking(context);
                    break;
                case ROW_REMOVE:
                    ProxyListsController.confirmRemove(getParentActivity(), list, this::finishFragment);
                    break;
            }
        });
        return fragmentView;
    }

    private void rebuild() {
        members = ProxyListsController.members(listId);
        online = 0;
        for (SharedConfig.ProxyInfo info : members) {
            if (info.available) {
                online++;
            }
        }
        fastest = ProxyListActivity.fastestOf(members);
        final List<SharedConfig.ProxyInfo> ordered = new ArrayList<>(members);
        if (sortBySpeed) {
            Collections.sort(ordered, ProxyListActivity::compareForList);
        }
        rows.clear();
        if ("url".equals(list.sourceType)) { // a list of one's own has no source and no updates (H8)
            rows.add(new Row(ROW_SOURCE, null));
            rows.add(new Row(ROW_UPDATED, null));
        }
        rows.add(new Row(ROW_ONLINE, null));
        rows.add(new Row(ProxyListsController.lastErrorText(list) != null ? ROW_ERROR : ROW_SHADOW, null));
        // Actions above the proxies, which can be hundreds; only Remove waits at the end, as in Telegram's own screens.
        final boolean update = "url".equals(list.sourceType);
        if (update) {
            rows.add(new Row(ROW_UPDATE_NOW, null));
        }
        if (online > 0) {
            rows.add(new Row(ROW_SHARE, null));
        }
        if (update || online > 0) {
            rows.add(new Row(ROW_SHADOW, null));
        }
        if (fastest != null) {
            rows.add(new Row(ROW_FASTEST, fastest));
        }
        rows.add(new Row(ROW_SORT, null));
        for (SharedConfig.ProxyInfo info : ordered) {
            rows.add(new Row(ROW_PROXY, info));
        }
        rows.add(new Row(ROW_SHADOW, null));
        rows.add(new Row(ROW_REMOVE, null));
        rows.add(new Row(ROW_SHADOW, null));
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void scheduleResort() {
        if (listView != null && ProxyCheckScheduler.getInstance().isIdle() && listView.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
            resortPending = false;
            rebuild();
        } else {
            resortPending = true;
        }
    }

    /** The same as tapping a row on the proxy screen. */
    private void connectTo(SharedConfig.ProxyInfo info) {
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        info.settings.toSharedPreferences(editor);
        editor.putBoolean("proxy_enabled", true);
        editor.commit();
        SharedConfig.currentProxy = info;
        ConnectionsManager.setProxySettings(true, info.settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged); // ends a pending auto-switch (R122)
    }

    /** Share working proxies (PLAN §3.3): one link per proxy that answered its last check, with its name. */
    private void shareWorking(Context context) {
        final StringBuilder links = new StringBuilder();
        for (SharedConfig.ProxyInfo info : members) {
            if (!info.available) {
                continue;
            }
            if (links.length() > 0) {
                links.append("\n\n");
            }
            links.append(ProxyListsController.linkWithName(info, ProxyListsController.displayName(info, listId)));
        }
        if (links.length() == 0) {
            return;
        }
        final Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, links.toString());
        final Intent chooserIntent = Intent.createChooser(shareIntent, getString(R.string.ShareLinks));
        chooserIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(chooserIntent);
    }

    private static String updatedText(ListsState.ListInfo l) {
        if (l.lastUpdatedAt <= 0) {
            return getString(R.string.ProxyListUpdatedNever);
        }
        final long minutes = Math.max(0, (System.currentTimeMillis() - l.lastUpdatedAt) / 60_000);
        if (minutes < 1) {
            return getString(R.string.ProxyListUpdatedJustNow);
        } else if (minutes < 60) {
            return LocaleController.formatString(R.string.ProxyListUpdatedMinutes, (int) minutes);
        } else if (minutes < 48 * 60) {
            return LocaleController.formatString(R.string.ProxyListUpdatedHours, (int) (minutes / 60));
        }
        return LocaleController.formatString(R.string.ProxyListUpdatedDays, (int) (minutes / (24 * 60)));
    }

    private void updateProxyCells() {
        if (listView == null) {
            return;
        }
        listView.forAllChild(view -> {
            if (view instanceof ProxyRowCell) {
                ((ProxyRowCell) view).updateStatus();
            }
        });
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyCheckDone) {
            final Object info = args.length > 0 ? args[0] : null;
            if (listView != null) {
                listView.forAllChild(view -> {
                    if (view instanceof ProxyRowCell && ((ProxyRowCell) view).getProxy() == info) {
                        ((ProxyRowCell) view).updateStatus();
                    }
                });
            }
            scheduleResort(); // counts, fastest and speed order catch up once the checks are done
        } else if (id == NotificationCenter.proxyListsUpdated) {
            list = ProxyListsStore.get().list(listId);
            if (list == null) {
                finishFragment(); // removed
                return;
            }
            rebuild();
        } else if (id == NotificationCenter.proxySettingsChanged || id == NotificationCenter.proxyChangedByRotation
                || id == NotificationCenter.didUpdateConnectionState) {
            updateProxyCells();
            if (adapter != null) {
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).kind == ROW_FASTEST) {
                        adapter.notifyItemChanged(i);
                    }
                }
            }
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        ListAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            switch (rows.get(position).kind) {
                case ROW_SHADOW:
                    return VIEW_TYPE_SHADOW;
                case ROW_HEADER:
                    return VIEW_TYPE_HEADER;
                case ROW_ERROR:
                    return VIEW_TYPE_INFO;
                case ROW_PROXY:
                    return VIEW_TYPE_PROXY;
                default:
                    return VIEW_TYPE_TEXT;
            }
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            final int position = holder.getAdapterPosition();
            if (position < 0 || position >= rows.size()) {
                return false;
            }
            final int kind = rows.get(position).kind;
            return kind == ROW_FASTEST || kind == ROW_PROXY || kind == ROW_SORT || kind == ROW_UPDATE_NOW
                    || kind == ROW_SHARE || kind == ROW_REMOVE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final View view;
            switch (viewType) {
                case VIEW_TYPE_SHADOW:
                    view = new ShadowSectionCell(context);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(context);
                    break;
                case VIEW_TYPE_PROXY:
                    view = new ProxyRowCell(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_TEXT:
                default:
                    view = new TextSettingsCell(context);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            final Row row = rows.get(position);
            switch (row.kind) {
                case ROW_SOURCE: {
                    final TextSettingsCell cell = text(holder, Theme.key_windowBackgroundWhiteBlackText);
                    cell.setTextAndValue(getString(R.string.ProxyListSource),
                            "url".equals(list.sourceType) ? ProxyListsController.hostOf(list.sourceValue) : list.sourceValue, true);
                    break;
                }
                case ROW_UPDATED:
                    text(holder, Theme.key_windowBackgroundWhiteBlackText).setTextAndValue(getString(R.string.ProxyListLastUpdated), updatedText(list), true);
                    break;
                case ROW_ONLINE:
                    text(holder, Theme.key_windowBackgroundWhiteBlackText).setTextAndValue(getString(R.string.ProxyListOnlineTitle),
                            LocaleController.formatString(R.string.ProxyListOnlineOf, online, members.size()), false);
                    break;
                case ROW_ERROR: {
                    final TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                    cell.setText(ProxyListsController.lastErrorText(list));
                    break;
                }
                case ROW_FASTEST: {
                    final boolean connected = row.proxy == SharedConfig.currentProxy && SharedConfig.isProxyEnabled();
                    text(holder, connected ? Theme.key_windowBackgroundWhiteBlueText6 : Theme.key_windowBackgroundWhiteBlueText4)
                            .setTextAndValue(getString(connected ? R.string.ProxyListConnectedFastest : R.string.ProxyListConnectFastest),
                                    LocaleController.formatString(R.string.ProxyListPingMs, row.proxy.ping), true);
                    break;
                }
                case ROW_SORT:
                    text(holder, Theme.key_windowBackgroundWhiteBlackText).setTextAndValue(getString(R.string.ProxyListSort),
                            getString(sortBySpeed ? R.string.ProxyListSortSpeed : R.string.ProxyListSortListOrder), true);
                    break;
                case ROW_PROXY: {
                    ProxyCheckScheduler.getInstance().request(row.proxy, CheckQueue.Priority.VISIBLE, false); // a row on screen
                    final boolean last = position + 1 >= rows.size() || rows.get(position + 1).kind != ROW_PROXY;
                    ((ProxyRowCell) holder.itemView).setProxy(row.proxy, ProxyListsController.displayName(row.proxy, listId), ProxyListsController.isPinned(row.proxy), !last);
                    break;
                }
                case ROW_UPDATE_NOW:
                    text(holder, Theme.key_windowBackgroundWhiteBlueText4).setText(getString(R.string.ProxyListUpdateNow), nextInCard(position));
                    break;
                case ROW_SHARE:
                    text(holder, Theme.key_windowBackgroundWhiteBlueText4).setText(LocaleController.formatString(R.string.ProxyListShareWorking, online), nextInCard(position));
                    break;
                case ROW_REMOVE:
                    text(holder, Theme.key_text_RedRegular).setText(getString(R.string.ProxyListRemoveButton), false);
                    break;
            }
        }

        /** Whether the next row is in the same card, so this one draws a divider. */
        private boolean nextInCard(int position) {
            return position + 1 < rows.size() && rows.get(position + 1).kind != ROW_SHADOW && rows.get(position + 1).kind != ROW_ERROR;
        }

        private TextSettingsCell text(RecyclerView.ViewHolder holder, int colorKey) {
            final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
            ThemeBind.textColor(cell.getTextView(), colorKey);
            return cell;
        }
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }
}
