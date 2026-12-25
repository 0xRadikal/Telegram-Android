package org.telegram.messenger;
public class UserConfig { public final static int MAX_ACCOUNT_COUNT = 4; public static int selectedAccount;
    /** Whether the account is logged in (a scenario sets it; the proxy screens work before login too). */
    public static boolean activated;
    private static final UserConfig INSTANCE = new UserConfig();
    public static UserConfig getInstance(int num) { return INSTANCE; }
    public boolean isClientActivated() { return activated; } }
