package org.telegram.messenger;
public class FileLog { public static java.util.List<String> lines = new java.util.ArrayList<>();
    public static void e(final String message) { d("E " + message); } public static void e(final Throwable e) { d("E " + e); }
    public static void d(final String message) { String l = String.format("%8.1f s  %s", AndroidUtilities.now / 1000.0, message); lines.add(l); if (System.getenv("SIM_QUIET") == null) System.out.println(l); } }
