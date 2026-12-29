package android.os;
/** The simulated clock (AndroidUtilities.now), so code timing itself with elapsedRealtime() sees time pass. */
public final class SystemClock { public static long elapsedRealtime() { return org.telegram.messenger.AndroidUtilities.now; } }
