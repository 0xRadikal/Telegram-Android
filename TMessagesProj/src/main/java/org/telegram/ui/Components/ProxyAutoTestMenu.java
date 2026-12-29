package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.BaseFragment;

/**
 * The "Auto-test proxies" row of the proxy screen and its menu (Proxy Lists, REVIEW R258): which proxies are tested by themselves while
 * the screen is open. Without lists there is one place only, and the choice is on or off.
 */
public final class ProxyAutoTestMenu {

    private ProxyAutoTestMenu() {
    }

    /** One proxy alone is tested when its row is seen, as before. */
    public static boolean isNeeded() {
        return SharedConfig.proxyList.size() > 1;
    }

    private static boolean hasLists() {
        return !ProxyListsStore.get().lists.isEmpty();
    }

    /** What the row says is chosen. */
    public static String value() {
        return name(ProxyCheckScheduler.getInstance().autoTest());
    }

    private static String name(int mode) {
        if (mode == ProxyCheckScheduler.AUTO_TEST_OFF) {
            return getString(R.string.ProxyListAutoSwitchOff);
        } else if (!hasLists()) {
            return getString(R.string.PasswordOn);
        }
        return getString(mode == ProxyCheckScheduler.AUTO_TEST_ALL_LISTS ? R.string.ProxyListAutoTestAllLists : R.string.ProxyListAutoTestOpenList);
    }

    /** @param onChanged another choice was made: the row shows it, and what is wanted now is tested */
    public static void show(BaseFragment fragment, View row, Runnable onChanged) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final int chosen = ProxyCheckScheduler.getInstance().autoTest();
        final boolean lists = hasLists();
        final ItemOptions options = ProxyRowMenu.rowOptions(fragment, row);
        options.addView(ProxyRowMenu.menuCaption(context, getString(R.string.ProxyListAutoTestWhen)));
        final int[] modes = lists
                ? new int[]{ProxyCheckScheduler.AUTO_TEST_OPEN_LIST, ProxyCheckScheduler.AUTO_TEST_ALL_LISTS, ProxyCheckScheduler.AUTO_TEST_OFF}
                : new int[]{ProxyCheckScheduler.AUTO_TEST_OPEN_LIST, ProxyCheckScheduler.AUTO_TEST_OFF};
        for (int mode : modes) {
            final boolean isChosen = chosen == mode || !lists && mode == ProxyCheckScheduler.AUTO_TEST_OPEN_LIST && chosen != ProxyCheckScheduler.AUTO_TEST_OFF;
            options.addChecked(isChosen, name(mode), () -> {
                if (!isChosen) {
                    ProxyCheckScheduler.getInstance().setAutoTest(mode);
                    onChanged.run();
                }
            });
        }
        options.addGap();
        options.addView(ProxyRowMenu.menuCaption(context, getString(R.string.ProxyListAutoTestInfo)));
        options.show();
    }
}
