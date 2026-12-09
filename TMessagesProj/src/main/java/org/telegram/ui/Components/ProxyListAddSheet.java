package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.ProxyListActivity;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.telegram.utils.proxy.lists.FetchPolicy;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyListLink;

import java.util.ArrayList;
import java.util.List;

/**
 * Proxy Lists (M4, PLAN §3.4): the "Add Proxy List" sheet, in the manner of the shared folder sheet. The list is
 * downloaded to show what it holds; nothing is added and no proxy is checked until the button is tapped, and the
 * text above it says that adding means checking (§5.4). The add uses that same download.
 */
public class ProxyListAddSheet extends BottomSheetWithRecyclerListView {

    private static final int SAMPLE_COUNT = 3; // keeps the consent text above the button in view (§5.4)
    private static final int ROW_HEADER = 0, ROW_PROXY = 1, ROW_MORE = 2, ROW_INFO = 3, ROW_SHADOW = 4;

    private final ProxyListLink link;
    private final ButtonWithCounterView button;
    private final ArrayList<Integer> rows = new ArrayList<>();
    private final ArrayList<String> rowTexts = new ArrayList<>();
    private ProxyListsController.Preview preview;
    private ListsState.ListInfo existing;
    private ProxyListsController.Problem problem;
    private Runnable cancel;
    private boolean busy;
    private RecyclerListView.SelectionAdapter adapter;

    /** Opens the sheet over the current screen; false if there is none to open it from. */
    public static boolean show(ProxyListLink link) {
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            return false;
        }
        new ProxyListAddSheet(fragment, link).show();
        return true;
    }

    private ProxyListAddSheet(BaseFragment fragment, ProxyListLink link) {
        super(fragment, false, false);
        this.link = link;

        button = new ButtonWithCounterView(getContext(), resourcesProvider).setRound();
        button.setOnClickListener(v -> onButton());
        containerView.addView(button, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL, 16, 10, 16, 10));
        recyclerListView.setPadding(dp(6), 0, dp(6), dp(68));
        fixNavigationBar(Theme.getColor(Theme.key_dialogBackground, resourcesProvider));

        load();
    }

    private void load() {
        preview = null;
        existing = null;
        problem = null;
        busy = true;
        updateRows();
        cancel = ProxyListsController.getInstance().preview(link, (p, ex, pr) -> {
            cancel = null;
            busy = false;
            preview = p;
            existing = ex;
            problem = pr;
            updateRows();
        });
    }

    private void onButton() {
        if (busy) {
            return;
        }
        if (preview != null) {
            busy = true;
            updateButton();
            ProxyListsController.getInstance().addPreviewed(preview, (list, existed, pr, proxies) -> {
                busy = false;
                if (pr != null) {
                    preview = null;
                    problem = pr;
                    updateRows();
                    return;
                }
                dismiss();
                if (list != null) {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_SUCCESS,
                            LocaleController.formatString(existed ? R.string.ProxyListAlreadyAdded : R.string.ProxyListAdded,
                                    ProxyListsController.displayTitle(list), proxies));
                    final BaseFragment fragment = getBaseFragment();
                    if (fragment instanceof ProxyListActivity) {
                        ((ProxyListActivity) fragment).selectList(list.id); // R125: its new tab
                    }
                }
            });
        } else if (existing != null) {
            dismiss();
            final BaseFragment fragment = getBaseFragment();
            if (fragment instanceof ProxyListActivity) {
                ((ProxyListActivity) fragment).selectList(existing.id); // R125: the list is a tab of this screen
            } else if (fragment != null) {
                fragment.presentFragment(new ProxyListActivity(existing.id));
            }
        } else if (isLimit(problem)) {
            dismiss(); // trying again cannot help: a list or proxies must be removed first
        } else {
            load(); // after a problem: Try Again
        }
    }

    /** The list or proxy limit: not a passing failure (R139). */
    private static boolean isLimit(ProxyListsController.Problem p) {
        return p != null && (p.failure == FetchPolicy.Failure.LIST_CAP || p.failure == FetchPolicy.Failure.PROXY_CAP);
    }

    private void updateRows() {
        rows.clear();
        rowTexts.clear();
        rows.add(ROW_HEADER);
        rowTexts.add(null);
        if (preview != null) {
            final List<String> sample = preview.sample(SAMPLE_COUNT);
            for (String s : sample) {
                rows.add(ROW_PROXY);
                rowTexts.add(s);
            }
            if (preview.count() > sample.size()) {
                rows.add(ROW_MORE);
                rowTexts.add(LocaleController.formatString(R.string.ProxyListMore, preview.count() - sample.size()));
            }
        }
        if (!busy || preview != null) {
            rows.add(ROW_INFO);
            rowTexts.add(infoText());
        } else {
            rows.add(ROW_SHADOW);
            rowTexts.add(null);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateButton();
    }

    private String infoText() {
        if (preview != null) {
            return LocaleController.formatString(R.string.ProxyListConsent, preview.host());
        }
        if (existing != null) {
            return LocaleController.formatString(R.string.ProxyListAlreadyAdded, ProxyListsController.displayTitle(existing));
        }
        if (problem != null) {
            return ProxyListsController.failureText(true, problem);
        }
        return null;
    }

    private void updateButton() {
        button.setLoading(busy);
        if (preview != null) {
            button.setText(LocaleController.formatPluralString("ProxyListAddCount", preview.count()), true); // "Add 1 Proxy" (R135)
        } else if (existing != null) {
            button.setText(getString(R.string.ProxyListOpen), true);
        } else if (problem != null) {
            button.setText(getString(isLimit(problem) ? R.string.Close : R.string.TryAgain), true);
        } else {
            button.setText(getString(R.string.ProxyListAddListRow), false);
        }
    }

    private String headerTitle() {
        if (preview != null) {
            return preview.title();
        }
        if (existing != null) {
            return ProxyListsController.displayTitle(existing);
        }
        return !TextUtils.isEmpty(link.name) ? link.name : ProxyListsController.hostOf(link.value);
    }

    private String headerSubtitle() {
        if (preview != null) {
            return LocaleController.formatPluralString("ProxyListCountFrom", preview.count(), preview.host());
        }
        if (busy) {
            return getString(R.string.Loading);
        }
        return ProxyListsController.hostOf(link.value);
    }

    @Override
    public void dismiss() {
        if (cancel != null) {
            cancel.run(); // a download still running: its result is dropped
            cancel = null;
        }
        super.dismiss();
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.ProxyListAddListRow);
    }

    @Override
    protected RecyclerListView.SelectionAdapter createAdapter(RecyclerListView listView) {
        return adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return false;
            }

            @Override
            public int getItemViewType(int position) {
                return rows.get(position);
            }

            @Override
            public int getItemCount() {
                return rows == null ? 0 : rows.size(); // the base class builds the adapter before this class's fields
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                final View view;
                final Context context = parent.getContext();
                switch (viewType) {
                    case ROW_HEADER:
                        view = new HeaderView(context);
                        break;
                    case ROW_INFO:
                        view = new TextInfoPrivacyCell(context, resourcesProvider);
                        break;
                    case ROW_SHADOW:
                        view = new ShadowSectionCell(context, resourcesProvider);
                        break;
                    case ROW_PROXY:
                    case ROW_MORE:
                    default:
                        view = new TextSettingsCell(context, resourcesProvider);
                        view.setBackgroundColor(Theme.getColor(Theme.key_dialogBackground, resourcesProvider));
                        break;
                }
                view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(view);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                switch (rows.get(position)) {
                    case ROW_HEADER:
                        ((HeaderView) holder.itemView).set(headerTitle(), headerSubtitle());
                        break;
                    case ROW_PROXY: {
                        final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                        cell.getTextView().setTextColor(Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider));
                        cell.setText(rowTexts.get(position), true);
                        break;
                    }
                    case ROW_MORE: {
                        final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                        cell.getTextView().setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
                        cell.setText(rowTexts.get(position), false);
                        break;
                    }
                    case ROW_INFO: {
                        final TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                        cell.setText(rowTexts.get(position));
                        break;
                    }
                }
            }
        };
    }

    /** The list's name and what it holds, centered, as at the top of the shared folder sheet. */
    private class HeaderView extends LinearLayout {
        private final TextView title;
        private final TextView subtitle;

        HeaderView(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(dp(24), dp(20), dp(24), dp(16));

            title = new TextView(context);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            title.setTypeface(AndroidUtilities.bold());
            title.setGravity(Gravity.CENTER);
            title.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider));
            addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitle = new TextView(context);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            subtitle.setGravity(Gravity.CENTER);
            subtitle.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, resourcesProvider));
            addView(subtitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }

        void set(String titleText, String subtitleText) {
            title.setText(titleText);
            subtitle.setText(subtitleText);
        }
    }
}
