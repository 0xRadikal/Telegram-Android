package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.utils.proxy.ProxyHosts;

import java.net.URI;

/**
 * The DNS row of the proxy screen and its menu (Proxy Lists, REVIEW R235): who finds the addresses of the proxies that have a name.
 * "Automatic" is right nearly always; the choice is for networks where that changes from day to day.
 */
public final class ProxyDnsMenu {

    private ProxyDnsMenu() {
    }

    /** The row is there if a proxy needs DNS. */
    public static boolean isNeeded() {
        for (SharedConfig.ProxyInfo info : SharedConfig.proxyList) {
            if (ProxyHosts.hasName(info.settings)) {
                return true;
            }
        }
        return false;
    }

    /** What the row says is chosen. */
    public static String value() {
        final int dns = ProxyHosts.dns();
        return dns == ProxyHosts.DNS_CUSTOM ? customName() : name(dns);
    }

    private static String name(int dns) {
        switch (dns) {
            case ProxyHosts.DNS_NETWORK:
                return getString(R.string.ProxyListDnsNetwork);
            case ProxyHosts.DNS_CLOUDFLARE:
                return "Cloudflare";
            case ProxyHosts.DNS_GOOGLE:
                return "Google";
            default:
                return getString(R.string.ProxyListDnsAutomatic);
        }
    }

    private static String customName() {
        try {
            final String host = new URI(ProxyHosts.customServer()).getHost();
            return host == null ? getString(R.string.ProxyListDnsCustom) : host;
        } catch (Exception e) {
            return getString(R.string.ProxyListDnsCustom);
        }
    }

    /** @param onChanged another choice was made: the row shows it */
    public static void show(BaseFragment fragment, View row, Runnable onChanged) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final int chosen = ProxyHosts.dns();
        final ItemOptions options = ProxyRowMenu.rowOptions(fragment, row);
        options.addView(ProxyRowMenu.menuCaption(context, getString(R.string.ProxyListDnsFinds)));
        for (int dns : new int[]{ProxyHosts.DNS_AUTOMATIC, ProxyHosts.DNS_NETWORK, ProxyHosts.DNS_CLOUDFLARE, ProxyHosts.DNS_GOOGLE}) {
            options.addChecked(chosen == dns, name(dns), () -> choose(dns, null, onChanged));
        }
        options.addChecked(chosen == ProxyHosts.DNS_CUSTOM, chosen == ProxyHosts.DNS_CUSTOM ? customName() : getString(R.string.ProxyListDnsCustom),
                () -> askServer(fragment, onChanged));
        options.addGap();
        options.addView(ProxyRowMenu.menuCaption(context, getString(R.string.ProxyListDnsInfo)));
        options.show();
    }

    private static void choose(int dns, String server, Runnable onChanged) {
        ProxyHosts.getInstance().setDns(dns, server);
        onChanged.run();
    }

    /** A server of the user's own. It is tried first: a wrong one would leave every proxy that has a name without its address. */
    private static void askServer(BaseFragment fragment, Runnable onChanged) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = ProxyRowMenu.dialogField(context, "dns.example.org", ProxyHosts.customServer());
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        final AlertDialog dialog = new AlertDialog.Builder(context, fragment.getResourceProvider())
                .setTitle(getString(R.string.ProxyListDnsServer))
                .setMessage(getString(R.string.ProxyListDnsServerInfo))
                .setView(container)
                .setPositiveButton(getString(R.string.Done), (d, which) -> {
                    final String server = ProxyHosts.serverFrom(editText.getText().toString());
                    if (server == null) {
                        AndroidUtilities.shakeView(editText); // no server: the dialog stays, with what was typed
                        return;
                    }
                    tryServer(context, fragment, server, () -> {
                        d.dismiss();
                        choose(ProxyHosts.DNS_CUSTOM, server, onChanged);
                    });
                })
                .setNegativeButton(getString(R.string.Cancel), (d, which) -> d.dismiss())
                .create();
        dialog.setDismissDialogByButtons(false);
        fragment.showDialog(dialog);
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    private static void tryServer(Context context, BaseFragment fragment, String server, Runnable use) {
        final AlertDialog progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER, fragment.getResourceProvider());
        progress.setCanCancel(false); // it ends by itself, after 5 s at the latest
        progress.showDelayed(300);
        ProxyHosts.getInstance().tryServer(server, answers -> {
            progress.dismiss();
            if (fragment.getParentActivity() == null || fragment.isFinished) {
                return;
            }
            if (answers) {
                use.run();
                return;
            }
            new AlertDialog.Builder(context, fragment.getResourceProvider())
                    .setTitle(getString(R.string.ProxyListDnsServer))
                    .setMessage(getString(R.string.ProxyListDnsServerSilent))
                    .setPositiveButton(getString(R.string.ProxyListDnsUseAnyway), (d, which) -> use.run())
                    .setNegativeButton(getString(R.string.Cancel), null)
                    .show();
        });
    }
}
