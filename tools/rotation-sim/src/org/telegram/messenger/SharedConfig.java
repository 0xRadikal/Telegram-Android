package org.telegram.messenger;
import java.util.ArrayList;
public class SharedConfig {
    public static class ProxyInfo { public org.telegram.utils.proxy.ProxySettings settings; public long ping; public boolean checking; public boolean available; public long availableCheckTime;
        public ProxyInfo(org.telegram.utils.proxy.ProxySettings proxySettings) { settings = proxySettings; }
        public String toString() { return settings.getAddress(); } }
    public static ArrayList<ProxyInfo> proxyList = new ArrayList<>();
    public static ProxyInfo currentProxy;
    public static boolean proxyRotationEnabled;
    public static int proxyRotationTimeout = 1;
    public static boolean proxyEnabled;
    public static boolean isProxyEnabled() { return proxyEnabled && currentProxy != null; }
    public static void loadProxyList() {}
    /** As Telegram's with Proxy Lists: "proxy_list" and the lists' state (reconciled) saved together. */
    public static void saveProxyList() { ProxyListsStore.save(); }
    /** As Telegram's: the chosen proxy is forgotten (and turned off), then it leaves the list. */
    public static void deleteProxy(ProxyInfo proxyInfo) { if (currentProxy == proxyInfo) { currentProxy = null; proxyEnabled = false; } proxyList.remove(proxyInfo); saveProxyList(); }
}
