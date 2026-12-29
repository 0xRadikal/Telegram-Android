package org.telegram.messenger;
/** Sim: the MTProto engine flag (ConnectionsManager reads it before native_init). */
public class AppGlobalConfig { public static boolean engine; public static boolean mtprotoEngineAtStart(int account) { return engine; } }
