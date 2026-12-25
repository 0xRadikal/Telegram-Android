package org.telegram.messenger;
import android.text.TextUtils;
import org.telegram.tgnet.TLRPC;
/** Stub: as Telegram's ChatObject, for the fields the proxy lists code reads. */
public class ChatObject {
    public static boolean isChannel(TLRPC.Chat chat) { return chat != null && chat.channel; }
    public static boolean isMegagroup(TLRPC.Chat chat) { return chat != null && chat.channel && chat.megagroup; }
    public static boolean isChannelAndNotMegaGroup(TLRPC.Chat chat) { return isChannel(chat) && !isMegagroup(chat); }
    /** As the real one: the main username, else the first active one. */
    public static String getPublicUsername(TLRPC.Chat chat) {
        if (chat == null) return null;
        if (!TextUtils.isEmpty(chat.username)) return chat.username;
        for (TLRPC.TL_username u : chat.usernames) if (u != null && u.active && !TextUtils.isEmpty(u.username)) return u.username;
        return null;
    }
}
