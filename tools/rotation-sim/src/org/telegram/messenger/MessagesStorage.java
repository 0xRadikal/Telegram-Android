package org.telegram.messenger;
import org.telegram.tgnet.TLRPC;
import java.util.ArrayList;
public class MessagesStorage {
    private static final MessagesStorage INSTANCE = new MessagesStorage();
    public static MessagesStorage getInstance(int num) { return INSTANCE; }
    public void putUsersAndChats(ArrayList<TLRPC.User> users, ArrayList<TLRPC.Chat> chats, boolean withTransaction, boolean useQueue) { }
}
