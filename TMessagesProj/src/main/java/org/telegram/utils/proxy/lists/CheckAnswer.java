package org.telegram.utils.proxy.lists;

/**
 * SPEC §5.4 (REVIEW R250): what a check of a proxy says. One answer is not enough. In Iran (measured on 2026-12-28 from inside the
 * country) the filter lets the first packets of a connection through and then nothing: of 94 proxies that answered one question,
 * 33 never answered a second or third, most others fell silent after some forty packets, each time again, and 6 worked as they do
 * elsewhere. All of them had the same green ping.
 * <p>
 * So a check asks {@link #QUESTIONS} questions, one after the other on one connection, and who wants to know whether the connection
 * lasts (auto-switch, Check Now) asks {@link #HOLD_QUESTIONS}. The native client answers with one number: the ping, once every
 * question has its answer; -1, if none has; or the same below zero, if the connection fell silent or was closed among them. With the
 * ping come how many answers there were, and how long the check went on after the first (jni/tgnet/ProxyCheckInfo.h, passed()). If the
 * proxy closed the connection, and it did not just fall silent, there were {@link #QUESTIONS} at least: it works (REVIEW R255).
 */
public final class CheckAnswer {
    /** The smallest number that no proxy of the 33 reached, and some to spare. */
    public static final int QUESTIONS = 5;
    /** More than any connection of the others carried: 16 to 45 questions in 108 such checks through that filter, 30 in the median. */
    public static final int HOLD_QUESTIONS = 64;
    /** So long a check goes on after its first answer, at most: 8 s with questions, and 10 s of silence (jni/tgnet/ConnectionsManager.cpp). */
    public static final long FURTHER_MS = 18_000;

    private static final long PING = (1 << 24) - 1;

    private CheckAnswer() {}

    /** Every question was answered: the proxy works. */
    public static boolean passed(long answer) {
        return answer >= 0;
    }

    /** How many questions were answered; 0 also if nobody counted (a WEB proxy's check). */
    public static int answered(long answer) {
        return answer == -1 ? 0 : (int) ((answer >= 0 ? answer : -1 - answer) >> 24 & 0xff);
    }

    /** How long the first answer took, in ms; -1: there was none. */
    public static long ping(long answer) {
        return answer == -1 ? -1 : (answer >= 0 ? answer : -1 - answer) & PING;
    }

    /** How long the check went on after the first answer: that was our questions' doing, not the link's. */
    public static long furtherMs(long answer) {
        return (answer >= 0 ? answer : -1 - answer) >> 32;
    }

    /** The proxy works, but its connection does not last: it answered enough questions to be called available, and not all. */
    public static boolean breaks(long answer) {
        return !passed(answer) && answered(answer) >= QUESTIONS;
    }

    /**
     * It answered, and its connection fell silent before the check was through: after one to four answers. Telegram does connect through it, for a
     * moment each time, and short messages pass. That is not "no answer" (REVIEW R263).
     */
    public static boolean isWeak(long answer) {
        return !passed(answer) && answered(answer) > 0 && answered(answer) < QUESTIONS;
    }

    /** Its connection has carried more than one that does not last. On a slow link a check has no time for so many questions, and says nothing. */
    public static boolean lasts(long answer) {
        return passed(answer) && answered(answer) >= HOLD_QUESTIONS;
    }

    /** What the native client says when every question was answered. */
    public static long passed(int answered, long ping, long furtherMs) {
        return Math.min(ping, PING) + ((long) Math.min(answered, 0xff) << 24) + (furtherMs << 32);
    }

    /** What it says about a connection that broke off. */
    public static long brokeOff(int answered, long ping, long furtherMs) {
        return answered <= 0 ? -1 : -1 - passed(answered, ping, furtherMs);
    }
}
