package org.telegram.messenger;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
public class MessagesController {
    public static android.content.SharedPreferences getGlobalMainSettings() { return ApplicationLoader.applicationContext.getSharedPreferences("mainconfig", 0); }
    private static final MessagesController INSTANCE = new MessagesController();
    public static MessagesController getInstance(int num) { return INSTANCE; }
    /** The app's own cache of users and chats by username (a scenario fills it). */
    public static final Map<String, TLObject> known = new HashMap<>();
    public TLObject getUserOrChat(String username) { return username == null ? null : known.get(username.toLowerCase(Locale.ROOT)); }
    /** The app's own chats by id (a scenario fills it). */
    public static final Map<Long, TLRPC.Chat> chats = new HashMap<>();
    public TLRPC.Chat getChat(Long id) { return id == null ? null : chats.get(id); }
    public void putUsers(ArrayList<TLRPC.User> users, boolean fromCache) { }
    public void putChats(ArrayList<TLRPC.Chat> chats, boolean fromCache) { }
    public static TLRPC.InputChannel getInputChannel(TLRPC.Chat chat) { TLRPC.InputChannel c = new TLRPC.InputChannel(); c.channel_id = chat.id; return c; }
}
