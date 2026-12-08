package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.Intent;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;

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
                .add(R.drawable.msg_share, getString(R.string.ShareLink), () -> share(fragment, info, name))
                .add(R.drawable.msg_copy, getString(R.string.CopyLink), () -> {
                    if (AndroidUtilities.addToClipboard(ProxyListsController.linkWithName(info, name))) {
                        BulletinFactory.of(fragment).createCopyLinkBulletin().show();
                    }
                })
                .show();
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
        final EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(editText, Theme.key_dialogTextBlack);
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint(getString(R.string.ProxyListNameHint));
        editText.setSingleLine(true);
        editText.setBackground(null);
        editText.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
        editText.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (name != null) {
            editText.setText(name);
            editText.setSelection(name.length());
        }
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
