package org.telegram.utils.proxy.lists;

/**
 * SPEC §5.4 (REVIEW R250): what a check of a proxy says. One answer is not enough. In Iran (measured on 2026-12-28 from inside the
 * country) the filter lets the first packets of a connection through and then nothing: of 94 proxies that answered one question,
 * 33 never answered a second or third, most others fell silent after some forty packets, each time again, and 6 worked as they do
 * elsewhere. All of them had the same green ping.
 * <p>
 * So a check asks {@link #QUESTIONS} questions, one after the other on one connection, and who wants to know whether the connection
 * lasts (auto-switch, Check Now) asks {@link #HOLD_QUESTIONS}. The native client answers with one number: the ping, once every
 * question has its answer; -1, if none has; or how many had one before the connection fell silent or was closed, and the ping. In
 * the number's upper half is how long the check went on after its first answer (jni/tgnet/ProxyCheckInfo.h, passed() and failed()).
 */
public final class CheckAnswer {
    /** The smallest number that no proxy of the 33 reached, and some to spare. */
    public static final int QUESTIONS = 5;
    /** More than any connection of the others carried: 16 to 45 questions in 108 such checks through that filter, 30 in the median. */
    public static final int HOLD_QUESTIONS = 64;

    private CheckAnswer() {}

    /** How many questions were answered before the connection broke off; 0 if none was, or if none is missing. */
    public static int answered(long answer) {
        return answer >= -1 ? 0 : (int) ((-1 - answer) & 0xff);
    }

    /** How long the first answer took, in ms; -1: there was none. */
    public static long ping(long answer) {
        return answer == -1 ? -1 : answer >= 0 ? answer & 0xffffffffL : (-1 - answer & 0xffffffffL) >> 8;
    }

    /** How long the check went on after the first answer: that was our questions' doing, not the link's. */
    public static long furtherMs(long answer) {
        return (answer >= 0 ? answer : -1 - answer) >> 32;
    }

    /** The proxy works, but its connection does not last: it answered enough questions to be called available, and not all. */
    public static boolean breaks(long answer) {
        return answered(answer) >= QUESTIONS;
    }

    /** What the native client says when every question was answered. */
    public static long passed(long ping, long furtherMs) {
        return ping + (furtherMs << 32);
    }

    /** What it says about a connection that broke off. */
    public static long brokeOff(int answered, long ping, long furtherMs) {
        return answered <= 0 ? -1 : -1 - (Math.min(answered, 0xff) + (ping << 8) + (furtherMs << 32));
    }
}
