package org.telegram.messenger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
public class NotificationCenter { private static int totalEvents = 1;
    public static final int showBulletin = totalEvents++, proxyListsUpdated = totalEvents++, proxyCheckDone = totalEvents++,
        proxySettingsChanged = totalEvents++, proxyChangedByRotation = totalEvents++, didUpdateConnectionState = totalEvents++,
        proxyChecksStarted = totalEvents++;
    public interface NotificationCenterDelegate { void didReceivedNotification(int id, int account, Object... args); }
    private static final NotificationCenter global = new NotificationCenter(-1);
    private static final NotificationCenter[] accounts = new NotificationCenter[UserConfig.MAX_ACCOUNT_COUNT];
    static { for (int i = 0; i < accounts.length; i++) accounts[i] = new NotificationCenter(i); }
    private final int account;
    private final Map<Integer, List<NotificationCenterDelegate>> observers = new HashMap<>();
    private NotificationCenter(int account) { this.account = account; }
    public static void reset() { for (NotificationCenter n : accounts) n.observers.clear(); global.observers.clear(); }
    public static NotificationCenter getGlobalInstance() { return global; } public static NotificationCenter getInstance(int num) { return accounts[num]; }
    public void addObserver(NotificationCenterDelegate observer, int id) { observers.computeIfAbsent(id, k -> new ArrayList<>()).add(observer); }
    public void postNotificationName(int id, Object... args) { for (NotificationCenterDelegate o : new ArrayList<>(observers.getOrDefault(id, new ArrayList<>()))) o.didReceivedNotification(id, account, args); } }
