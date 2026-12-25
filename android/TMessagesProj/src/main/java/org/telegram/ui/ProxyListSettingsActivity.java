package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarDoneButton;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.EditTextCell;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ProxyRowMenu;
import org.telegram.ui.Components.SectionsScrollView;
import org.telegram.utils.proxy.lists.FetchPolicy;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListsState;

/**
 * Proxy Lists (REVIEW R140): a list's settings, the counterpart of v2rayNG's subscription screen in Telegram's own form
 * (the stock proxy screen's sections, the folder editor's Save and "Apply changes?"):
 * <ul>
 * <li>its name;</li>
 * <li>its link: a list of one's own can get one and then updates itself from it, and a list can lose its link and keep
 * its proxies as a list of one's own;</li>
 * <li>automatic updates on or off, and how often: from 15 minutes to a day, as the list says, or any number of minutes
 * from 15 to 7 days ("Custom");</li>
 * <li>whether auto-switch may use its proxies;</li>
 * <li>Update Now and Remove List.</li>
 * </ul>
 * Save applies everything at once; leaving with changes asks first.
 */
public class ProxyListSettingsActivity extends BaseFragment {

    private static final int done_button = 1;
    /**
     * "Update every", in minutes; 0 is "as the list says". With "Custom…" these are 8 entries, as many as fit above the
     * row on a phone (a ninth pushed the menu over the row, run 48345431821); any other value is "Custom".
     */
    private static final int[] INTERVALS = {0, 15, 30, 60, 360, 720, 1440};

    private final String listId;
    private SectionsScrollView scrollView;
    private SimpleActionBarDoneButton doneItem;
    private EditTextCell nameCell;
    private EditTextCell linkCell;
    private TextInfoPrivacyCell linkInfoCell;
    private View updatesSection;
    private TextCheckCell autoUpdateCell;
    private TextSettingsCell intervalCell;
    private TextInfoPrivacyCell updatesInfoCell;
    private TextCheckCell autoSwitchCell;
    private TextSettingsCell updateNowCell;
    private TextSettingsCell restoreCell;

    private boolean autoUpdate;
    private boolean autoSwitch;
    private int intervalMinutes;
    private String savedName;
    private String savedLink;
    private boolean savedAutoUpdate;
    private boolean savedAutoSwitch;
    private int savedInterval;

    public ProxyListSettingsActivity(String listId) {
        super();
        this.listId = listId;
    }

    private ListsState.ListInfo list() {
        return ProxyListsStore.get().list(listId);
    }

    @Override
    public boolean onFragmentCreate() {
        final ListsState.ListInfo l = list();
        if (l == null) {
            return false;
        }
        savedName = l.title == null ? "" : l.title;
        savedLink = "url".equals(l.sourceType) && l.sourceValue != null ? l.sourceValue : "";
        savedAutoUpdate = autoUpdate = l.autoUpdate;
        savedAutoSwitch = autoSwitch = l.autoSwitch;
        savedInterval = intervalMinutes = l.updateIntervalMinutes;
        return super.onFragmentCreate();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Nullable
    @Override
    protected SectionsScrollView getScrollViewForSimpleGlass() {
        return scrollView;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setTitle(getString(R.string.ProxyListEditList));
        simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
        if (parentLayout != null && parentLayout.isLayersLayout()) {
            simpleActionBar.setOccupyStatusBar(false);
        }
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (checkDiscard(true)) {
                        finishFragment();
                    }
                } else if (id == done_button) {
                    save();
                }
            }
        });
        doneItem = simpleActionBar.createDoneButton(done_button, getString(R.string.Save));

        fragmentView = new FrameLayout(context);
        final FrameLayout frameLayout = (FrameLayout) fragmentView;
        final LinearLayout layout = new SectionsScrollView.SectionsLinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        scrollView = new SectionsScrollView(context, layout, getResourceProvider());
        scrollView.setDrawBackground(true);
        scrollView.setFillViewport(true);
        scrollView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        frameLayout.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        scrollView.addView(layout, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final ListsState.ListInfo l = list();
        final boolean manual = l != null && !"url".equals(l.sourceType);

        // Name
        layout.addView(header(context, getString(R.string.ProxyListNameHeader)));
        nameCell = new EditTextCell(context, nameHint(l), false, false, Limits.MAX_NAME_CODE_POINTS, getResourceProvider()) {
            @Override
            protected void onTextChanged(CharSequence newText) {
                super.onTextChanged(newText);
                updateDone(true);
            }
        };
        nameCell.setText(savedName);
        nameCell.editText.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        layout.addView(nameCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        layout.addView(new ShadowSectionCell(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Link
        layout.addView(header(context, getString(R.string.ProxyListLinkHeader)));
        linkCell = new EditTextCell(context, getString(R.string.ProxyListLinkFieldHint), false, false, -1, getResourceProvider()) {
            @Override
            protected void onTextChanged(CharSequence newText) {
                super.onTextChanged(newText);
                updateSections(true);
                updateDone(true);
            }
        };
        linkCell.editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        linkCell.editText.setImeOptions(EditorInfo.IME_ACTION_DONE);
        linkCell.setText(savedLink);
        linkCell.editText.setSelection(0); // its start, the host, says which list it is (setText puts the cursor at the end)
        layout.addView(linkCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        linkInfoCell = new TextInfoPrivacyCell(context);
        linkInfoCell.setText(getString(manual ? R.string.ProxyListLinkInfoManual : R.string.ProxyListLinkInfoUrl));
        layout.addView(linkInfoCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Updates: only with a link
        final LinearLayout updates = new LinearLayout(context);
        updates.setOrientation(LinearLayout.VERTICAL);
        updatesSection = updates;
        autoUpdateCell = new TextCheckCell(context);
        selectorBackground(autoUpdateCell);
        autoUpdateCell.setTextAndCheck(getString(R.string.ProxyListAutoUpdate), autoUpdate, true);
        autoUpdateCell.setOnClickListener(v -> {
            autoUpdate = !autoUpdate;
            autoUpdateCell.setChecked(autoUpdate);
            updateSections(true);
            updateDone(true);
        });
        updates.addView(autoUpdateCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        intervalCell = new ProxyRowMenu.MenuRowCell(context); // its menu lifts it as a rounded card
        selectorBackground(intervalCell);
        intervalCell.setOnClickListener(this::showIntervals);
        updates.addView(intervalCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        layout.addView(updates, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updatesInfoCell = new TextInfoPrivacyCell(context);
        layout.addView(updatesInfoCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Auto-switch
        autoSwitchCell = new TextCheckCell(context);
        selectorBackground(autoSwitchCell);
        autoSwitchCell.setTextAndCheck(getString(R.string.ProxyListUseForAutoSwitch), autoSwitch, false);
        autoSwitchCell.setOnClickListener(v -> {
            autoSwitch = !autoSwitch;
            autoSwitchCell.setChecked(autoSwitch);
            updateDone(true);
        });
        layout.addView(autoSwitchCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final TextInfoPrivacyCell autoSwitchInfo = new TextInfoPrivacyCell(context);
        autoSwitchInfo.setText(getString(R.string.ProxyListUseForAutoSwitchInfo));
        layout.addView(autoSwitchInfo, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Update Now (the saved link) and Remove List
        updateNowCell = new TextSettingsCell(context);
        selectorBackground(updateNowCell);
        ThemeBind.textColor(updateNowCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        updateNowCell.setText(getString(R.string.ProxyListUpdateNow), true);
        updateNowCell.setOnClickListener(v -> ProxyListsController.updateNow(listId));
        layout.addView(updateNowCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        // Round 12: proxies deleted from this list stay out of its updates; this brings them back (with the next update).
        restoreCell = new TextSettingsCell(context);
        selectorBackground(restoreCell);
        ThemeBind.textColor(restoreCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        restoreCell.setOnClickListener(v -> {
            ProxyListsController.restoreDeleted(listId);
            restoreCell.setVisibility(View.GONE);
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, getString(R.string.ProxyListDeletedRestored)).show();
        });
        final int deleted = ProxyListsController.deletedCount(listId);
        restoreCell.setText(LocaleController.formatPluralString("ProxyListRestoreDeleted", deleted), true);
        restoreCell.setVisibility(deleted > 0 ? View.VISIBLE : View.GONE);
        layout.addView(restoreCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final TextSettingsCell removeCell = new TextSettingsCell(context);
        selectorBackground(removeCell);
        ThemeBind.textColor(removeCell.getTextView(), Theme.key_text_RedRegular);
        removeCell.setText(getString(R.string.ProxyListRemoveButton), false);
        removeCell.setOnClickListener(v -> {
            final ListsState.ListInfo current = list();
            if (current != null && getParentActivity() != null) {
                ProxyListsController.confirmRemove(getParentActivity(), current, this::finishFragment);
            }
        });
        layout.addView(removeCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        layout.addView(new ShadowSectionCell(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        updateSections(false);
        updateDone(false);
        return fragmentView;
    }

    private static HeaderCell header(Context context, String text) {
        final HeaderCell h = new HeaderCell(context);
        h.setText(text);
        return h;
    }

    private static void selectorBackground(View view) {
        ThemeBind.selectorBackground(view, Theme.getSelectorDrawable(true), ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
    }

    /** For a list with a link, an empty name gives the list's own name back: the hint says which. */
    private static String nameHint(ListsState.ListInfo l) {
        if (l != null && "url".equals(l.sourceType)) {
            final String own = !TextUtils.isEmpty(l.providerTitle) ? l.providerTitle : ProxyListsController.hostOf(l.sourceValue);
            if (!TextUtils.isEmpty(own)) {
                return own;
            }
        }
        return getString(R.string.ProxyListNameHintList);
    }

    private String nameText() {
        return nameCell == null ? savedName : nameCell.getText().toString();
    }

    private String linkText() {
        return linkCell == null ? savedLink : linkCell.getText().toString().trim();
    }

    private boolean hasChanges() {
        return !TextUtils.equals(nameText().trim(), savedName) || !TextUtils.equals(linkText(), savedLink)
                || autoUpdate != savedAutoUpdate || autoSwitch != savedAutoSwitch || intervalMinutes != savedInterval;
    }

    private void updateDone(boolean animated) {
        if (doneItem != null) {
            doneItem.setActive(hasChanges(), animated);
        }
    }

    /** The updates section only means something with a link; Update Now works on the saved link. */
    private void updateSections(boolean animated) {
        if (updatesSection == null || updateNowCell == null) {
            return; // not built yet
        }
        final boolean withLink = !TextUtils.isEmpty(linkText());
        updatesSection.setVisibility(withLink ? View.VISIBLE : View.GONE);
        updatesInfoCell.setVisibility(withLink ? View.VISIBLE : View.GONE);
        intervalCell.setEnabled(autoUpdate);
        intervalCell.setAlpha(autoUpdate ? 1f : .5f);
        intervalCell.setTextAndValue(getString(R.string.ProxyListUpdateEvery), intervalText(intervalMinutes), animated, false);
        final ListsState.ListInfo l = list();
        String info = getString(R.string.ProxyListUpdatesInfo);
        if (l != null && l.lastUpdatedAt > 0 && TextUtils.equals(linkText(), savedLink)) {
            info = info + " " + LocaleController.formatString(R.string.ProxyListLastUpdate, ProxyListPage.agoText(l));
        }
        updatesInfoCell.setText(info);
        updateNowCell.setVisibility(!TextUtils.isEmpty(savedLink) && TextUtils.equals(linkText(), savedLink) ? View.VISIBLE : View.GONE);
    }

    /** "6 hours"; 0 is "as the list says (…)". */
    private String intervalText(int minutes) {
        if (minutes <= 0) {
            final ListsState.ListInfo l = list();
            final int own = FetchPolicy.intervalMinutes(0, l != null ? l.updateIntervalHours : 0, l != null ? l.metaUpdateIntervalHours : 0);
            return LocaleController.formatString(R.string.ProxyListIntervalAsList, duration(own));
        }
        return duration(minutes);
    }

    static String duration(int minutes) {
        if (minutes % 1440 == 0) {
            return LocaleController.formatPluralString("Days", minutes / 1440);
        }
        if (minutes % 60 == 0) {
            return LocaleController.formatPluralString("Hours", minutes / 60);
        }
        return LocaleController.formatPluralString("Minutes", minutes);
    }

    private void showIntervals(View anchor) {
        if (!autoUpdate) {
            return;
        }
        final ItemOptions options = ProxyRowMenu.rowOptions(this, anchor);
        for (int minutes : INTERVALS) {
            options.addChecked(minutes == intervalMinutes, 0, intervalText(minutes), () -> setInterval(minutes));
        }
        // A custom value is this entry, checked and named ("Custom: 45 minutes"), so the menu keeps its 8 entries.
        final boolean custom = intervalMinutes > 0 && !isPreset(intervalMinutes);
        options.addChecked(custom, 0, custom ? LocaleController.formatString(R.string.ProxyListIntervalCustomValue, duration(intervalMinutes))
                : getString(R.string.ProxyListIntervalCustom), this::askCustomInterval);
        options.show();
    }

    private void setInterval(int minutes) {
        intervalMinutes = minutes;
        updateSections(true);
        updateDone(true);
    }

    private static boolean isPreset(int minutes) {
        for (int m : INTERVALS) {
            if (m == minutes) {
                return true;
            }
        }
        return false;
    }

    /** Any whole number of minutes from 15 to 7 days, as v2rayNG's subscription screen takes it. */
    private void askCustomInterval() {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = ProxyRowMenu.dialogField(context, getString(R.string.ProxyListIntervalMinutesHint),
                intervalMinutes > 0 ? String.valueOf(intervalMinutes) : null);
        editText.setInputType(InputType.TYPE_CLASS_NUMBER);
        editText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        final AlertDialog dialog = new AlertDialog.Builder(context, getResourceProvider())
                .setTitle(getString(R.string.ProxyListUpdateEvery))
                .setMessage(LocaleController.formatString(R.string.ProxyListIntervalCustomInfo, Limits.MIN_UPDATE_MINUTES,
                        Limits.MAX_UPDATE_MINUTES, duration(Limits.MAX_UPDATE_MINUTES)))
                .setView(container)
                .setPositiveButton(getString(R.string.Done), (d, which) -> {
                    final int minutes = Utilities.parseInt(editText.getText());
                    if (minutes < Limits.MIN_UPDATE_MINUTES || minutes > Limits.MAX_UPDATE_MINUTES) {
                        AndroidUtilities.shakeView(editText); // out of range: the dialog stays, with what was typed
                        return;
                    }
                    d.dismiss();
                    setInterval(minutes);
                })
                .setNegativeButton(getString(R.string.Cancel), (d, which) -> d.dismiss())
                .create();
        dialog.setDismissDialogByButtons(false);
        showDialog(dialog);
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    private void save() {
        if (!hasChanges()) {
            finishFragment();
            return;
        }
        final ProxyListsController.SaveResult result = ProxyListsController.saveListSettings(listId, nameText(), linkText(),
                autoUpdate, intervalMinutes, autoSwitch);
        switch (result) {
            case NAME_EMPTY:
                shake(nameCell);
                BulletinFactory.of(this).createErrorBulletin(getString(R.string.ProxyListNameEmpty)).show();
                return;
            case LINK_INVALID:
                shake(linkCell);
                BulletinFactory.of(this).createErrorBulletin(getString(R.string.ProxyListLinkInvalid)).show();
                return;
            case LINK_IN_USE:
                shake(linkCell);
                BulletinFactory.of(this).createErrorBulletin(getString(R.string.ProxyListLinkInUse)).show();
                return;
            case OK:
            default:
                finishFragment();
        }
    }

    private static void shake(View view) {
        AndroidUtilities.shakeView(view);
        try {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        } catch (Exception ignore) {
        }
    }

    /** As the folder editor: leaving with changes asks to apply or discard them. */
    private boolean checkDiscard(boolean invoked) {
        if (!hasChanges()) {
            return true;
        }
        if (invoked && getParentActivity() != null) {
            new AlertDialog.Builder(getParentActivity())
                    .setTitle(getString(R.string.FilterDiscardTitle))
                    .setMessage(getString(R.string.ProxyListDiscardAlert))
                    .setPositiveButton(getString(R.string.ApplyTheme), (dialog, which) -> save())
                    .setNegativeButton(getString(R.string.PassportDiscard), (dialog, which) -> finishFragment())
                    .show();
        }
        return false;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        return checkDiscard(invoked);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (list() == null) {
            finishFragment(); // removed meanwhile
        }
    }
}
