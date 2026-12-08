package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.utils.proxy.lists.Limits;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayList;
import java.util.List;

/**
 * Proxy Lists (M4, H7, PLAN §3.6): the menu of a proxy in a list. Connect, Rename, Pin, Share and Copy Link, the
 * last two with the proxy's name in the link (SPEC §2). Proxies of My Proxies keep Telegram's own selection mode.
 */
public final class ProxyRowMenu {

    private ProxyRowMenu() {
    }

    /** @param listId the list the row belongs to, for the name the list gives; @param connect taps the row */
    public static void show(BaseFragment fragment, View row, SharedConfig.ProxyInfo info, String listId, Runnable connect) {
        if (fragment == null || fragment.getParentActivity() == null || info == null) {
            return;
        }
        final String name = ProxyListsController.displayName(info, listId);
        final boolean pinned = ProxyListsController.isPinned(info);
        final boolean current = info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled();
        ItemOptions.makeOptions(fragment, row)
                .addIf(!current, R.drawable.msg_link, getString(R.string.ConnectingConnectProxy), connect)
                .add(R.drawable.msg_edit, getString(R.string.Rename), () -> rename(fragment, info, name))
                .add(pinned ? R.drawable.msg_unpin : R.drawable.msg_pin, getString(pinned ? R.string.ProxyListUnpin : R.string.ProxyListPin), () -> {
                    ProxyListsController.setPinned(info, !pinned);
                    if (!pinned) {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, getString(R.string.ProxyListPinned)).show();
                    }
                })
                .add(R.drawable.msg_addfolder, getString(R.string.ProxyListAddToList), () -> chooseList(fragment, listId, list -> added(fragment, java.util.Collections.singletonList(info), list)))
                .addIf(ProxyListsController.isManual(ProxyListsStore.get().list(listId)), R.drawable.msg_delete, getString(R.string.ProxyListRemoveFromList), true,
                        () -> ProxyListsController.removeFromList(info, listId))
                .add(R.drawable.msg_share, getString(R.string.ShareLink), () -> share(fragment, info, name))
                .add(R.drawable.msg_copy, getString(R.string.CopyLink), () -> {
                    if (AndroidUtilities.addToClipboard(ProxyListsController.linkWithName(info, name))) {
                        BulletinFactory.of(fragment).createCopyLinkBulletin().show();
                    }
                })
                .show();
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
                .setTitle(getString(R.string.ProxyListAddToList))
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
        final EditTextBoldCursor editText = nameField(context, getString(R.string.ProxyListNameHintList), null);
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListCreateTitle))
                .setView(container)
                .setPositiveButton(getString(R.string.Create), (dialog, which) -> {
                    final ListsState.ListInfo l = ProxyListsController.createManualList(editText.getText().toString());
                    if (l == null) {
                        BulletinFactory.of(fragment).createErrorBulletin(TextUtils.isEmpty(editText.getText())
                                ? getString(R.string.ProxyListNameEmpty)
                                : LocaleController.formatString(R.string.ProxyListErrorListLimit, Limits.MAX_LISTS)).show();
                        return;
                    }
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, LocaleController.formatString(R.string.ProxyListCreated, ProxyListsController.displayTitle(l))).show();
                    if (created != null) {
                        created.run(l);
                    }
                })
                .setNegativeButton(getString(R.string.Cancel), null)
                .show();
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    /** R125: a list's own name, from its tab's menu; empty goes back to the name the list gives itself. */
    public static void askRenameList(BaseFragment fragment, ListsState.ListInfo list) {
        final Context context = fragment.getParentActivity();
        if (context == null || list == null) {
            return;
        }
        final EditTextBoldCursor editText = nameField(context, getString(R.string.ProxyListNameHintList), ProxyListsController.displayTitle(list));
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListRenameList))
                .setView(container)
                .setPositiveButton(getString(R.string.Save), (dialog, which) -> ProxyListsController.renameList(list.id, editText.getText().toString()))
                .setNegativeButton(getString(R.string.Cancel), null)
                .show();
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

    private static EditTextBoldCursor nameField(Context context, String hint, String value) {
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

    private static void share(BaseFragment fragment, SharedConfig.ProxyInfo info, String name) {
        final Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, ProxyListsController.linkWithName(info, name));
        final Intent chooser = Intent.createChooser(shareIntent, getString(R.string.ShareLink));
        chooser.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        fragment.getParentActivity().startActivity(chooser);
    }

    /** The proxy's own name; empty goes back to the list's name, or the address. */
    private static void rename(BaseFragment fragment, SharedConfig.ProxyInfo info, String name) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = nameField(context, getString(R.string.ProxyListNameHint), name);
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListRenameTitle))
                .setView(container)
                .setPositiveButton(getString(R.string.Save), (dialog, which) -> ProxyListsController.rename(info, editText.getText().toString()))
                .setNegativeButton(getString(R.string.Cancel), null)
                .show();
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }
}
