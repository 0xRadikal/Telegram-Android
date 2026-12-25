package org.telegram.messenger;
public class ApplicationLoader {
    public static volatile android.content.Context applicationContext = new android.content.Context() {};
    public static volatile boolean mainInterfacePaused = true;
    /** StatsController.TYPE_MOBILE 0, TYPE_WIFI 1, TYPE_ROAMING 2. */
    public static int networkType = 1;
    public static int getAutodownloadNetworkType() { return networkType; }
    public static int getCurrentNetworkType() { return networkType; }
    public static boolean online = true;
    public static boolean isNetworkOnline() { return online; }
}
