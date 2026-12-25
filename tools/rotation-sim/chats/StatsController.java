package org.telegram.messenger;
/** Stub: what the app has received, of anything. */
public class StatsController {
    public static final int TYPE_MOBILE = 0, TYPE_WIFI = 1, TYPE_ROAMING = 2, TYPE_TOTAL = 6;
    static final StatsController INSTANCE = new StatsController();
    public static long received;
    public static StatsController getInstance(int num) { return INSTANCE; }
    public long getReceivedBytesCount(int network, int type) { return network == TYPE_WIFI ? received : 0; }
}
