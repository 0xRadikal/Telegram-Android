package org.telegram.tgnet;
import java.util.ArrayList;
/** Stub: only the TL objects the proxy lists code uses, with the fields it reads (names as in Telegram's TLRPC). */
public class TLRPC {
    public static class TL_help_getNearestDc extends TLObject {}
    public static class TL_error extends TLObject { public int code; public String text;
        public TL_error() { } public TL_error(int code, String text) { this.code = code; this.text = text; } }
    public static class Dialog extends TLObject { }
    public static class messages_Dialogs extends TLObject { public ArrayList<Dialog> dialogs = new ArrayList<>(); }
    public static class TL_messages_getDialogs extends TLObject { public int limit; public int folder_id; }
    public static class User extends TLObject { public long id; public String username; public ArrayList<TL_username> usernames = new ArrayList<>(); }
    public static class Chat extends TLObject { public long id; public String title; public String username; public boolean min; public boolean channel = true;
        public boolean megagroup; public ArrayList<TL_username> usernames = new ArrayList<>(); }
    public static class TL_username extends TLObject { public String username; public boolean active; public boolean editable;
        public TL_username() { } public TL_username(String username, boolean active) { this.username = username; this.active = active; } }
    public static class Peer extends TLObject { public long user_id, chat_id, channel_id; }
    public static class TL_peerChannel extends Peer { }
    public static class TL_peerUser extends Peer { }
    public static class TL_peerChat extends Peer { }
    public static class MessageFwdHeader extends TLObject { public Peer from_id; public String from_name; }
    public static class WebPage extends TLObject { public String url, display_url, type, site_name, title, description; }
    public static class TL_webPage extends WebPage { }
    public static class TL_webPagePending extends WebPage { }
    public static class MessageMedia extends TLObject { public WebPage webpage; }
    public static class TL_messageMediaEmpty extends MessageMedia { }
    public static class TL_messageMediaWebPage extends MessageMedia { }
    public static class InputChannel extends TLObject { public long channel_id; }
    public static class TL_contacts_resolveUsername extends TLObject { public int flags; public String username; public String referer; }
    public static class TL_contacts_resolvedPeer extends TLObject { public Peer peer;
        public ArrayList<Chat> chats = new ArrayList<>(); public ArrayList<User> users = new ArrayList<>(); }
    public static class TL_channels_getFullChannel extends TLObject { public InputChannel channel; }
    public static class ChatFull extends TLObject { public String about; public int pinned_msg_id; }
    public static class TL_messages_chatFull extends TLObject { public ChatFull full_chat;
        public ArrayList<Chat> chats = new ArrayList<>(); public ArrayList<User> users = new ArrayList<>(); }
    public static class TL_channels_getMessages extends TLObject { public InputChannel channel; public ArrayList<Integer> id = new ArrayList<>(); }
    public static class MessageEntity extends TLObject { public int offset, length; public String url; }
    public static class TL_messageEntityTextUrl extends MessageEntity { }
    public static class TL_messageEntityUrl extends MessageEntity { }
    public static class ReplyMarkup extends TLObject { }
    public static class TL_replyInlineMarkup extends ReplyMarkup {
        public ArrayList<org.telegram.tgnet.tl.TL_keyboard.KeyboardInlineButtonRow> rows = new ArrayList<>(); }
    public static class Message extends TLObject { public int id; public String message;
        public ArrayList<MessageEntity> entities = new ArrayList<>(); public ReplyMarkup reply_markup;
        public Peer peer_id; public MessageFwdHeader fwd_from; public MessageMedia media = new TL_messageMediaEmpty(); }
    public static class messages_Messages extends TLObject { public ArrayList<Message> messages = new ArrayList<>();
        public ArrayList<Chat> chats = new ArrayList<>(); public ArrayList<User> users = new ArrayList<>(); }
}
