package org.telegram.ui.Components;

import android.content.Context;
import android.os.Build;
import android.telephony.TelephonyManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyLink;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Only in builds for testers (they write logs): what this app has seen of one proxy, as a text to paste into a report of a bug. Telegram's own "Send Logs"
 * has everybody's messages in it. This has nothing but the lines about proxies, names and connections, which know a proxy by the hash of its address; every
 * address that is left is struck out.
 */
public final class ProxyReport {
    private static final int TAIL = 3 * 1024 * 1024, LINES = 260;
    private static final Pattern WANTED = Pattern.compile("proxy lists: |proxy names: |chat pages: |engine connection|engine proxy check|engine nothing whole|does not fit|makes? way|engine session|_timeout|== Call ");
    private static final Pattern NOT_WANTED = Pattern.compile("account[1-9]: ");
    private static final Pattern ADDRESS = Pattern.compile("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b|\\b[0-9a-fA-F]{1,4}(:[0-9a-fA-F]{0,4}){3,7}\\b");

    private ProxyReport() {
    }

    public static boolean isThere() {
        return BuildVars.DEBUG_VERSION && BuildVars.LOGS_ENABLED;
    }

    public static void copy(BaseFragment fragment, SharedConfig.ProxyInfo info) {
        final StringBuilder out = new StringBuilder(head(info));
        final String tag = ProxyCheckScheduler.tag(ProxyListsStore.identity(info.settings));
        Utilities.globalQueue.postRunnable(() -> {
            final List<String> own = new ArrayList<>(), all = new ArrayList<>();
            collect(newest(false), tag, own, all);
            final List<String> net = new ArrayList<>();
            collect(newest(true), tag, own, net);
            append(out, "this proxy", own, 80);
            append(out, "all", all, LINES);
            append(out, "network", net, LINES);
            AndroidUtilities.runOnUIThread(() -> {
                AndroidUtilities.addToClipboard(out.toString());
                if (fragment.getParentActivity() != null) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.copy, "Report copied: no addresses, names or messages in it").show();
                }
            });
        });
    }

    private static String head(SharedConfig.ProxyInfo info) {
        final StringBuilder b = new StringBuilder("PROXY REPORT\n");
        String carrier = "?";
        try {
            carrier = ((TelephonyManager) ApplicationLoader.applicationContext.getSystemService(Context.TELEPHONY_SERVICE)).getNetworkOperatorName();
        } catch (Throwable ignore) {
        }
        final int account = UserConfig.selectedAccount;
        b.append(BuildVars.BUILD_VERSION_STRING).append(" Android ").append(Build.VERSION.SDK_INT).append(", network ").append(ApplicationLoader.getAutodownloadNetworkType())
                .append(" (").append(carrier).append("), roaming ").append(ApplicationLoader.isRoaming()).append(", state ").append(ConnectionsManager.getInstance(account).getConnectionState()).append('\n');
        final ProxyCheckScheduler s = ProxyCheckScheduler.getInstance();
        b.append("auto-switch ").append(SharedConfig.proxyRotationEnabled).append(' ').append(SharedConfig.proxyRotationTimeout).append(", fastest ").append(ProxyListsController.isSwitchToFastest())
                .append(", auto-test ").append(s.autoTest()).append(", dns ").append(ProxyHosts.dns()).append(", proxies ").append(SharedConfig.proxyList.size()).append('\n');
        final ProxySettings p = info.settings;
        final ListsState.ProxyMeta m = ProxyListsStore.meta(ProxyListsStore.identity(p), false);
        final long now = System.currentTimeMillis();
        b.append("it: ").append(ProxyCheckScheduler.tag(ProxyListsStore.identity(p))).append(' ').append(p.getType()).append(p.getType() == ProxySettings.Type.MTPROTO && ProxyLink.isFakeTls(p.getSecret()) ? " fake-tls" : "")
                .append(ProxyHosts.hasName(p) ? ProxyHosts.getInstance().isUnknown(p) ? " name, no address" : " name" : " address").append(info == SharedConfig.currentProxy ? ", in use " + SharedConfig.isProxyEnabled() : "")
                .append(", available ").append(info.available).append(" ping ").append(info.ping).append(" checking ").append(info.checking).append(" drops ").append(s.isDropping(info)).append(" lasts ").append(s.lasts(info));
        if (m != null) {
            b.append(", checked ").append(ago(now, m.lastCheckAt)).append(", ok ").append(ago(now, m.lastOkAt)).append(' ').append(m.lastGoodLatencyMs).append(" ms, failures ").append(m.failStreak);
        }
        return b.append('\n').toString();
    }

    private static String ago(long now, long at) {
        return at <= 0 ? "never" : (now - at) / 1000 + " s ago";
    }

    /** The log of this start of the app: the app's own, or tgnet's. */
    private static File newest(boolean net) {
        final File dir = AndroidUtilities.getLogsDir();
        final File[] files = dir == null ? null : dir.listFiles();
        File best = null;
        if (files != null) {
            for (File f : files) {
                final String n = f.getName();
                if (n.endsWith(".txt") && n.endsWith("_net.txt") == net && !n.endsWith("_mtproto.txt") && !n.endsWith("_tonlib.txt") && (best == null || f.lastModified() > best.lastModified())) {
                    best = f;
                }
            }
        }
        return best;
    }

    private static void collect(File file, String tag, List<String> own, List<String> all) {
        if (file == null) {
            return;
        }
        try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
            f.seek(Math.max(0, f.length() - TAIL));
            final byte[] tail = new byte[(int) (f.length() - f.getFilePointer())];
            f.readFully(tail);
            for (String line : new String(tail, StandardCharsets.UTF_8).split("\n")) {
                if (!WANTED.matcher(line).find() || NOT_WANTED.matcher(line).find()) {
                    continue;
                }
                final String clean = ADDRESS.matcher(line.replace("D/tmessages: ", "").replace(" debug: ", " ")).replaceAll("#");
                (line.contains(tag) ? own : all).add(clean.length() > 170 ? clean.substring(0, 170) : clean);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void append(StringBuilder out, String name, List<String> lines, int most) {
        out.append("--- ").append(name).append(" (").append(lines.size()).append(")\n");
        for (int i = Math.max(0, lines.size() - most); i < lines.size(); i++) {
            out.append(lines.get(i)).append('\n');
        }
    }
}
