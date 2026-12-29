package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.core.text.BidiFormatter;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.ProxyRowCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.ProxySettingsActivity;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayList;
import java.util.List;

/**
 * Proxy Lists (M4, H7, PLAN §3.6): the menu of a proxy in a list. Connect, Rename, Pin, Share and Copy Link, the
 * last two with the proxy's name in the link (SPEC §2). Proxies of My Proxies keep Telegram's own selection mode.
 */
public final class ProxyRowMenu {

    /** The corners of Telegram's list sections (RecyclerListView.setSections, SectionsLinearLayout). */
    private static final int SECTION_RADIUS_DP = 16;

    /**
     * A menu on a row of a rounded section. Above the dim the row is drawn alone, without its section's corners (the
     * section draws or masks them), so it showed as a square white cut-out. A row that is an {@link ItemOptions.ScrimView}
     * lifts as a rounded card instead, its corners rounding in with the dim, as Telegram's news cards do (NewsActivity).
     */
    public static ItemOptions rowOptions(BaseFragment fragment, View row) {
        final ItemOptions options = ItemOptions.makeOptions(fragment, row);
        if (row instanceof ItemOptions.ScrimView) {
            options.setRoundRadius(AndroidUtilities.dp(SECTION_RADIUS_DP));
        }
        return options;
    }

    /**
     * Telegram's settings row, liftable by {@link #rowOptions}. ScrimView's defaults are what ItemOptions does for any
     * view (its own bounds, drawn as it is), so only the rounded clip changes.
     */
    public static class MenuRowCell extends TextSettingsCell implements ItemOptions.ScrimView {
        public MenuRowCell(Context context) {
            super(context);
        }
    }

    private ProxyRowMenu() {
    }

    /**
     * A line of small grey text in a menu (round 12: the Auto-switch row's menu explains itself there, not in
     * paragraphs on the screen). As wide as the menu's items, never wider (ItemOptions' fit_width_tag).
     */
    public static TextView menuCaption(Context context, CharSequence text) {
        final TextView caption = new TextView(context);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        ThemeBind.textColor(caption, Theme.key_windowBackgroundWhiteGrayText);
        caption.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(8), AndroidUtilities.dp(18), AndroidUtilities.dp(6));
        caption.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        caption.setText(text);
        caption.setTag(R.id.fit_width_tag, 1);
        return caption;
    }

    /** @param listId the list the row belongs to, for the name the list gives; @param connect taps the row */
    public static void show(BaseFragment fragment, View row, SharedConfig.ProxyInfo info, String listId, Runnable connect) {
        show(fragment, row, info, listId, connect, null, null);
    }

    /**
     * @param onPinChanged runs after Pin or Unpin (the list moves the row: a pinned one goes to the top), or null
     * @param onSelect     "Select": the tab's selection mode starts with this row (round 13: every tab); null: none
     */
    public static void show(BaseFragment fragment, View row, SharedConfig.ProxyInfo info, String listId, Runnable connect,
                            Runnable onPinChanged, Runnable onSelect) {
        if (fragment == null || fragment.getParentActivity() == null || info == null) {
            return;
        }
        final String name = ProxyListsController.displayName(info, listId);
        final boolean pinned = ProxyListsController.isPinned(info);
        final boolean current = info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled();
        final boolean inMyProxies = ListMerger.MY_PROXIES.equals(listId);
        rowOptions(fragment, row)
                .addIf(!current, R.drawable.msg_link, getString(R.string.ConnectingConnectProxy), connect)
                // Round 13: this proxy alone, checked again now; the answer comes in a bulletin.
                .add(R.drawable.msg_speed, getString(R.string.ProxyListCheckNow), () -> checkNow(fragment, info, name))
                .addIf(ProxyReport.isThere(), R.drawable.msg_log, "Copy report (test build)", () -> ProxyReport.copy(fragment, info))
                .addIf(onSelect != null, R.drawable.msg_select, getString(R.string.Select), onSelect)
                .addGap()
                // Round 13: kept in My Proxies too, so it stays when its list drops it.
                .addIf(!inMyProxies && !ProxyListsController.isInMyProxies(info), R.drawable.msg_saved, getString(R.string.ProxyListSaveToMy), () -> {
                    if (ProxyListsController.saveToMyProxies(java.util.Collections.singletonList(info)) > 0) {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, getString(R.string.ProxyListSavedToMy)).show();
                    }
                })
                .add(pinned ? R.drawable.msg_unpin : R.drawable.msg_pin, getString(pinned ? R.string.ProxyListUnpin : R.string.ProxyListPin), () -> {
                    ProxyListsController.setPinned(info, !pinned);
                    if (onPinChanged != null) {
                        onPinChanged.run();
                    }
                    if (!pinned) {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, getString(R.string.ProxyListPinned)).show();
                    }
                })
                .add(R.drawable.msg_edit, getString(R.string.Rename), () -> rename(fragment, info, name, listId))
                .add(R.drawable.msg_addfolder, getString(R.string.ProxyListAddToList), () -> chooseList(fragment, listId, list -> added(fragment, java.util.Collections.singletonList(info), list)))
                .addIf(ProxyListsController.isManual(ProxyListsStore.get().list(listId)), R.drawable.msg_remove, getString(R.string.ProxyListRemoveFromList),
                        () -> ProxyListsController.removeFromList(info, listId))
                .addGap()
                .add(R.drawable.msg_share, getString(R.string.ShareLink), () -> share(fragment, info, listId))
                .add(R.drawable.msg_copy, getString(R.string.CopyLink), () -> {
                    if (AndroidUtilities.addToClipboard(ProxyListsController.shareLink(info, listId))) { // M5: with list=
                        BulletinFactory.of(fragment).createCopyLinkBulletin().show();
                    }
                })
                // Round 12, the owner: "you can't delete a proxy". Any proxy but the one in use, with Undo.
                .addGapIf(!current)
                .addIf(!current, R.drawable.msg_delete, getString(R.string.Delete), true, () -> delete(fragment, info))
                .show();
    }

    /**
     * "Check Now" (round 13): the proxy is checked again at once, and a bulletin says how it answered, as the row's
     * ping alone may not change. Nothing shows if the screen closed meanwhile.
     */
    public static void checkNow(BaseFragment fragment, SharedConfig.ProxyInfo info, String name) {
        final String title = TextUtils.isEmpty(name) ? ProxyRowCell.address(info.settings) : name;
        ProxyCheckScheduler.getInstance().checkNow(info, ms -> {
            if (fragment.getParentActivity() == null || fragment.getFragmentView() == null) {
                return;
            }
            final long briefly = ms != null && ms == -1 ? ProxyCheckScheduler.getInstance().answeredBriefly(info) : 0;
            if (ms != null && ms != -1 && ProxyCheckScheduler.getInstance().breaksOff(info)) {
                BulletinFactory.of(fragment).createErrorBulletin(sentence(R.string.ProxyListCheckedUnstable, title, ms)).setDuration(Bulletin.DURATION_LONG).show();
            } else if (ms != null && ms != -1) { // as the scheduler counts it: -1 is no answer, anything else a ping (0 too)
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, sentence(R.string.ProxyListCheckedOk, title, ms)).show();
            } else if (briefly > 0) { // it is Unavailable all the same: nothing gets through (REVIEW R263)
                BulletinFactory.of(fragment).createErrorBulletin(sentence(R.string.ProxyListCheckedUnstable, title, briefly)).setDuration(Bulletin.DURATION_LONG).show();
            } else if (ProxyHosts.getInstance().isUnknown(info.settings)) { // nobody was asked: no DNS has its address (REVIEW R262)
                BulletinFactory.of(fragment).createErrorBulletin(sentence(R.string.ProxyListCheckedNoAddress, title)).setDuration(Bulletin.DURATION_LONG).show();
            } else {
                // Round 15: shown as long as an answer (2.75 s). An error bulletin's own 1.5 s was short for its two
                // lines, and the answer, the shorter news, stayed almost twice as long.
                BulletinFactory.of(fragment).createErrorBulletin(sentence(R.string.ProxyListCheckedNoAnswer, title))
                        .setDuration(Bulletin.DURATION_LONG).show();
            }
        });
    }

    /**
     * Round 15: a Check Now bulletin's sentence ({@code res}), the proxy's name its %1$s and {@code rest} what follows.
     * <ul>
     *   <li>The name is isolated in the sentence's own direction (BidiFormatter: marks, and an embedding when its
     *   script runs the other way). A Persian name first in the English "%1$s answered in %2$d ms" made the whole
     *   sentence right to left, the answer read before the name (emulator run 49449733849).</li>
     *   <li>The bulletin shows two lines of text and cuts the rest, and the answer comes after the name: a name too
     *   long for both lines gives way at its end, keeping as much of it as fits.</li>
     * </ul>
     */
    static String sentence(int res, String name, Object... rest) {
        final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.SANS_SERIF); // Bulletin.LottieLayout's text: 15dp sans-serif
        // As TextView.setTextSize(COMPLEX_UNIT_DIP, 15) sizes it: not rounded up as dp() rounds (42 px for 41.25 at
        // density 2.75 cut a name that fit: emulator run 49456206259).
        paint.setTextSize(15 * AndroidUtilities.density);
        // Its width on a phone: the screen's less the bulletin's padding (2 x 16dp), its icon (56dp) and the text's end
        // (16dp), each rounded as LayoutHelper rounds it. Tablets and landscape show it as wide as its text: the
        // screen's short side then.
        final int width = Math.max(AndroidUtilities.dp(120),
                Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - 3 * AndroidUtilities.dp(16) - AndroidUtilities.dp(56));
        // The sentence's direction: its own words' (a translation may be right to left), not the placeholders'.
        final String words = getString(res).replaceAll("%(\\d+\\$)?[a-z]", "");
        final BidiFormatter bidi = BidiFormatter.getInstance(TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(words, 0, words.length()));
        final String whole = format(res, bidi.unicodeWrap(name), rest);
        if (lineCount(whole, paint, width) <= 2) {
            return whole;
        }
        float fits = 0, tooLong = paint.measureText(name);
        for (int i = 0; i < 12 && tooLong - fits > 1; i++) { // the widest cut of the name that keeps two lines
            final float mid = (fits + tooLong) / 2;
            if (lineCount(format(res, bidi.unicodeWrap(cut(name, paint, mid)), rest), paint, width) <= 2) {
                fits = mid;
            } else {
                tooLong = mid;
            }
        }
        return format(res, bidi.unicodeWrap(cut(name, paint, fits)), rest);
    }

    private static String cut(String name, TextPaint paint, float width) {
        return TextUtils.ellipsize(name, paint, width, TextUtils.TruncateAt.END).toString();
    }

    private static String format(int res, String name, Object... rest) {
        final Object[] args = new Object[rest.length + 1];
        args[0] = name;
        System.arraycopy(rest, 0, args, 1, rest.length);
        return LocaleController.formatString(res, args);
    }

    /** Lines of {@code text} at {@code width}, broken as a TextView breaks them; no hyphens (Android 10's default). */
    private static int lineCount(CharSequence text, TextPaint paint, int width) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
                .getLineCount();
    }

    /**
     * Round 16, "Remove unavailable" (H4, REVIEW R169): asks first, as Telegram's own Delete All Proxies does, then
     * takes the list's (or My Proxies') unavailable proxies out of it, with one Undo. The dialog says how many, from
     * where, and what stays: pinned proxies and the one chosen, and those also in another list.
     */
    public static void confirmRemoveUnavailable(BaseFragment fragment, String listId) {
        final ListsState.ListInfo l = listId == null ? null : ProxyListsStore.get().list(listId);
        if (fragment == null || fragment.getParentActivity() == null || l == null) {
            return;
        }
        final List<SharedConfig.ProxyInfo> now = ProxyListsController.unavailableIn(listId);
        if (now.isEmpty()) {
            BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.ProxyListNoUnavailable)).show();
            return;
        }
        final int n = now.size();
        final String where = ListMerger.MY_PROXIES.equals(listId) ? getString(R.string.ProxyListMyProxies) : ProxyListsController.displayTitle(l);
        final StringBuilder text = new StringBuilder(LocaleController.formatPluralString("ProxyListRemoveUnavailableText", n, where));
        if (ProxyListsController.anyAlsoElsewhere(now, listId)) {
            text.append("\n\n").append(LocaleController.formatPluralString("ProxyListRemoveUnavailableElsewhere", n));
        }
        if ("url".equals(l.sourceType)) {
            text.append("\n\n").append(LocaleController.formatPluralString("ProxyListRemoveUnavailableKeptOut", n));
        }
        if (ProxyListsController.unavailableKept(listId) > 0) {
            text.append("\n\n").append(getString(R.string.ProxyListRemoveUnavailablePinnedStay));
        }
        final AlertDialog dialog = new AlertDialog.Builder(fragment.getParentActivity())
                .setTitle(getString(R.string.ProxyListRemoveUnavailableTitle))
                .setMessage(text.toString())
                .setPositiveButton(getString(R.string.Remove), (d, which) -> removeUnavailable(fragment, listId))
                .setNegativeButton(getString(R.string.Cancel), null)
                .create();
        fragment.showDialog(dialog); // the fragment's dialog: it goes when the screen does
        // Red, as Telegram's own Delete All Proxies. Builder.makeRed acts only in Builder.show(), not on create(): the
        // emulator showed this button blue (run 49517252374).
        dialog.redPositive();
    }

    private static void removeUnavailable(BaseFragment fragment, String listId) {
        final List<ProxyListsController.Deleted> removed = ProxyListsController.removeUnavailable(listId);
        if (removed.isEmpty()) {
            // They answered, or started being checked, while the dialog was open.
            BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.ProxyListNoUnavailable)).show();
            return;
        }
        boolean keptOut = false;
        for (ProxyListsController.Deleted d : removed) {
            keptOut |= d.keptOutOfLists();
        }
        final String title = LocaleController.formatPluralString("ProxyListUnavailableRemoved", removed.size());
        // One list: "the list" (Delete's "their lists" was wrong here; a proxy also in My Proxies stays there).
        final String subtitle = keptOut ? LocaleController.formatPluralString("ProxyListUnavailableKeptOutInfo", removed.size()) : null;
        BulletinFactory.of(fragment).createUndoBulletin(title, subtitle, () -> ProxyListsController.undoDeletes(removed), null).show();
    }

    /** Deletes the proxy (from every list; a list with a source keeps it out of its updates), with Undo. */
    private static void delete(BaseFragment fragment, SharedConfig.ProxyInfo info) {
        final ProxyListsController.Deleted d = ProxyListsController.deleteProxy(info);
        if (d == null) {
            return;
        }
        BulletinFactory.of(fragment).createUndoBulletin(getString(R.string.ProxyListProxyDeleted),
                d.keptOutOfLists() ? getString(R.string.ProxyListProxyDeletedInfo) : null,
                () -> ProxyListsController.undoDelete(d), null).show();
    }

    /**
     * H8: picks a list of one's own (not {@code excludeListId}), or makes a new one, then calls {@code picked}.
     * Lists with a source are not offered: their updates would not keep what is added by hand.
     */
    public static void chooseList(BaseFragment fragment, String excludeListId, Utilities.Callback<ListsState.ListInfo> picked) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final List<ListsState.ListInfo> lists = new ArrayList<>();
        for (ListsState.ListInfo l : ProxyListsController.manualLists()) {
            if (!l.id.equals(excludeListId)) {
                lists.add(l);
            }
        }
        if (lists.isEmpty()) {
            askNewList(fragment, picked);
            return;
        }
        final CharSequence[] items = new CharSequence[lists.size() + 1];
        for (int i = 0; i < lists.size(); i++) {
            items[i] = ProxyListsController.displayTitle(lists.get(i));
        }
        items[lists.size()] = getString(R.string.ProxyListNewList);
        new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListAddToListTitle)) // a title without the menu item's "…" (R135)
                .setItems(items, (dialog, which) -> {
                    if (which < lists.size()) {
                        picked.run(lists.get(which));
                    } else {
                        askNewList(fragment, picked);
                    }
                })
                .setNegativeButton(getString(R.string.Cancel), null)
                .show();
    }

    /** H8: "Create a List": a name (an emoji in it is fine), then the new list. */
    public static void askNewList(BaseFragment fragment, Utilities.Callback<ListsState.ListInfo> created) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = dialogField(context, getString(R.string.ProxyListNameHintList), null);
        nameDialog(context, getString(R.string.ProxyListCreateTitle), editText, getString(R.string.Create), text -> {
            if (!ProxyListsController.isValidListName(text)) {
                return false; // the field shakes, the dialog stays (R139)
            }
            final ListsState.ListInfo l = ProxyListsController.createManualList(text);
            if (l == null) {
                BulletinFactory.of(fragment).createErrorBulletin(LocaleController.formatString(R.string.ProxyListErrorListLimit, Limits.MAX_LISTS)).show();
                return true;
            }
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, LocaleController.formatString(R.string.ProxyListCreated, ProxyListsController.displayTitle(l))).show();
            if (created != null) {
                created.run(l);
            }
            return true;
        });
    }

    /**
     * A name dialog in the manner of Telegram's own (gift collections): Done on the keyboard saves too, and a name
     * {@code accept} refuses shakes the field and keeps the dialog open, rather than closing it with nothing done.
     */
    private static void nameDialog(Context context, String title, EditTextBoldCursor editText, String positive,
                                   Utilities.CallbackReturn<String, Boolean> accept) {
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        final AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(title)
                .setView(container)
                .setPositiveButton(positive, (d, which) -> submitName(d, editText, accept))
                .setNegativeButton(getString(R.string.Cancel), (d, which) -> d.dismiss())
                .create();
        dialog.setDismissDialogByButtons(false);
        editText.setImeOptions(EditorInfo.IME_ACTION_DONE);
        editText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitName(dialog, editText, accept);
                return true;
            }
            return false;
        });
        dialog.show();
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    private static void submitName(AlertDialog dialog, EditTextBoldCursor editText, Utilities.CallbackReturn<String, Boolean> accept) {
        final Boolean done = accept.run(editText.getText().toString());
        if (done != null && done) {
            dialog.dismiss();
        } else {
            AndroidUtilities.shakeView(editText);
            try {
                editText.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * R141: "Add Proxy" of a list of one's own, or of My Proxies: links pasted at once (a message with links in it is
     * fine), or one proxy entered by hand on Telegram's own proxy screen.
     */
    public static void showAddProxy(BaseFragment fragment, View anchor, String listId) {
        if (fragment == null || fragment.getParentActivity() == null || listId == null) {
            return;
        }
        rowOptions(fragment, anchor)
                .add(R.drawable.msg_link, getString(R.string.ProxyListPasteLinks), () -> askLinks(fragment, listId))
                .add(R.drawable.msg_edit, getString(R.string.ProxyListEnterManually), () -> enterManually(fragment, listId))
                .show();
    }

    /** Telegram's own proxy screen; a list of one's own gets what is saved there (ProxyListsController.setAddTarget). */
    private static void enterManually(BaseFragment fragment, String listId) {
        if (!ListMerger.MY_PROXIES.equals(listId)) {
            ProxyListsController.setAddTarget(listId);
        }
        fragment.presentFragment(new ProxySettingsActivity() {
            @Override
            public void onFragmentDestroy() {
                super.onFragmentDestroy();
                ProxyListsController.setAddTarget(null);
            }
        });
    }

    private static void askLinks(BaseFragment fragment, String listId) {
        final Context context = fragment.getParentActivity();
        final ListsState.ListInfo list = ProxyListsStore.get().list(listId);
        if (context == null || list == null) {
            return;
        }
        final EditTextBoldCursor editText = dialogField(context, getString(R.string.ProxyListPasteLinksHint), null);
        editText.setSingleLine(false);
        editText.setMinLines(2);
        editText.setMaxLines(6);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        final String title = ListMerger.MY_PROXIES.equals(listId) ? getString(R.string.ProxyListMyProxies) : ProxyListsController.displayTitle(list);
        final AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListPasteLinksTitle))
                .setView(container)
                .setPositiveButton(getString(R.string.Add), (d, which) -> {
                    final ProxyListsController.AddLinksResult r = ProxyListsController.addLinks(listId, editText.getText().toString());
                    if (r.found == 0) {
                        AndroidUtilities.shakeView(editText); // nothing to add: the dialog stays, with what was pasted
                        BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.ProxyListNoLinksFound)).show();
                        return;
                    }
                    d.dismiss();
                    if (r.added > 0) {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check,
                                LocaleController.formatPluralString("ProxyListLinksAdded", r.added, title)).show();
                    } else if (r.limit) {
                        BulletinFactory.of(fragment).createErrorBulletin(LocaleController.formatString(R.string.ProxyListErrorProxyLimit, Limits.MAX_TOTAL_PROXIES)).show();
                    } else if (r.already > 0) {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, LocaleController.formatString(R.string.ProxyListLinksAlready, title)).show();
                    } else {
                        BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.ProxyListNoLinksFound)).show();
                    }
                })
                .setNegativeButton(getString(R.string.Cancel), (d, which) -> d.dismiss())
                .create();
        dialog.setDismissDialogByButtons(false);
        dialog.show();
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    /** Adds proxies to a list and says so. */
    public static void added(BaseFragment fragment, List<SharedConfig.ProxyInfo> infos, ListsState.ListInfo list) {
        final int n = ProxyListsController.addToList(infos, list.id);
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, n == 1 && infos.size() == 1
                ? LocaleController.formatString(R.string.ProxyListAddedTo, ProxyListsController.displayTitle(list))
                : LocaleController.formatString(R.string.ProxyListAddedToCount, n, ProxyListsController.displayTitle(list))).show();
    }

    /** A text field for a dialog, in the style of Telegram's own (the folder name, the link name). */
    public static EditTextBoldCursor dialogField(Context context, String hint, String value) {
        final EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(editText, Theme.key_dialogTextBlack);
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint(hint);
        editText.setSingleLine(true);
        editText.setBackground(null);
        editText.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
        editText.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (value != null) {
            editText.setText(value);
            editText.setSelection(value.length());
        }
        return editText;
    }

    private static void share(BaseFragment fragment, SharedConfig.ProxyInfo info, String listId) {
        final Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, ProxyListsController.shareLink(info, listId));
        final Intent chooser = Intent.createChooser(shareIntent, getString(R.string.ShareLink));
        chooser.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        fragment.getParentActivity().startActivity(chooser);
    }

    /** The proxy's own name; empty goes back to the list's name, or the address. */
    private static void rename(BaseFragment fragment, SharedConfig.ProxyInfo info, String name, String listId) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = dialogField(context, getString(R.string.ProxyListNameHint), name);
        final String listName = listId != null ? ProxyListsController.nameIn(info, listId) : null;
        nameDialog(context, getString(R.string.ProxyListRenameTitle), editText, getString(R.string.Save), text -> {
            // Empty clears it: the list's name or the address comes back. Saved as the list's own name, the proxy
            // keeps following the list rather than holding a copy (R139).
            ProxyListsController.rename(info, listName != null && listName.equals(text.trim()) ? "" : text);
            return true;
        });
    }
}
