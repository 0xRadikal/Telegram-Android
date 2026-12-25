package org.telegram.messenger;

import android.text.TextUtils;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.utils.proxy.lists.CuratorBinding;
import org.telegram.utils.proxy.lists.CuratorCheck;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyListCard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Proxy Lists, M5 (SPEC §7.2, H10): checks the curator of a list, the channel the list names (profile-channel), with
 * Telegram. The channel confirms the list by its description or its pinned post (CuratorBinding), or the list was
 * added from the channel's own Proxy List post (§12.3). A check needs a logged-in account; before login, and until a
 * check verifies the channel, the list shows it as a plain claim ("via @channel", §7.4). A verdict is looked at again
 * once a day (CuratorCheck). Nothing is shown to the user while checking: a check runs in the background, and one that
 * cannot finish (no network, a flood wait) keeps the last verdict and is tried again an hour later.
 * UI thread only, like the lists themselves.
 */
public final class ProxyCuratorVerifier {

    private static final ProxyCuratorVerifier INSTANCE = new ProxyCuratorVerifier();

    public static ProxyCuratorVerifier getInstance() {
        return INSTANCE;
    }

    /** Lists whose check is running. */
    private final Set<String> running = new HashSet<>();

    private ProxyCuratorVerifier() {
    }

    private static boolean loggedIn(int account) {
        try {
            return UserConfig.getInstance(account).isClientActivated();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Checks every list whose curator is due (CuratorCheck.isDue); nothing before login. */
    public void checkDue() {
        final int account = UserConfig.selectedAccount;
        if (!loggedIn(account)) {
            return;
        }
        final long now = System.currentTimeMillis();
        for (ListsState.ListInfo l : new ArrayList<>(ProxyListsStore.get().lists)) {
            if (CuratorCheck.isDue(l, now)) {
                start(l, account);
            }
        }
    }

    /** After a list was fetched: its curator, if due (the list may name a channel now, or another one). */
    public void checkIfDue(String listId) {
        final int account = UserConfig.selectedAccount;
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l != null && loggedIn(account) && CuratorCheck.isDue(l, System.currentTimeMillis())) {
            start(l, account);
        }
    }

    private void start(ListsState.ListInfo l, int account) {
        if (!running.add(l.id)) {
            return;
        }
        final String listId = l.id;
        final String channel = l.providerChannel;
        final String url = l.sourceValue;
        final String postedBy = l.curatorPostedBy;
        FileLog.d("proxy lists: checking the curator of a list");
        resolve(account, channel, (chat, definite) -> {
            if (chat == null) {
                finish(listId, channel, url, null, definite);
                return;
            }
            if (!ChatObject.isChannel(chat)) {
                finish(listId, channel, url, null, true); // a user or a group, not a channel: not a curator
                return;
            }
            // A channel may have several usernames, and the list may name any of them: the list's own spelling when the
            // channel has it, else the channel's main username (which then does not match: not this channel).
            final String actual = new ProxyListCard.Poster(chat.title, ProxyListCards.usernames(chat)).evidenceFor(channel);
            final TLRPC.TL_channels_getFullChannel req = new TLRPC.TL_channels_getFullChannel();
            req.channel = MessagesController.getInputChannel(chat);
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (!(response instanceof TLRPC.TL_messages_chatFull)) {
                    finish(listId, channel, url, null, definiteError(error));
                    return;
                }
                final TLRPC.TL_messages_chatFull full = (TLRPC.TL_messages_chatFull) response;
                MessagesController.getInstance(account).putUsers(full.users, false);
                MessagesController.getInstance(account).putChats(full.chats, false);
                final String about = full.full_chat != null ? full.full_chat.about : null;
                final int pinnedId = full.full_chat != null ? full.full_chat.pinned_msg_id : 0;
                final String reason = CuratorBinding.reason(channel, actual, postedBy, about, null, url);
                if (reason != null || pinnedId == 0) {
                    finish(listId, channel, url, reason, true);
                    return;
                }
                final TLRPC.TL_channels_getMessages pinnedReq = new TLRPC.TL_channels_getMessages();
                pinnedReq.channel = MessagesController.getInputChannel(chat);
                pinnedReq.id.add(pinnedId);
                ConnectionsManager.getInstance(account).sendRequest(pinnedReq, (r2, e2) -> AndroidUtilities.runOnUIThread(() -> {
                    if (!(r2 instanceof TLRPC.messages_Messages)) {
                        finish(listId, channel, url, null, definiteError(e2));
                        return;
                    }
                    final ArrayList<TLRPC.Message> messages = ((TLRPC.messages_Messages) r2).messages;
                    final String pinnedText = messages.isEmpty() ? null : textWithLinks(messages.get(0));
                    finish(listId, channel, url, CuratorBinding.reason(channel, actual, postedBy, about, pinnedText, url), true);
                }), ConnectionsManager.RequestFlagFailOnServerErrors);
            }), ConnectionsManager.RequestFlagFailOnServerErrors);
        });
    }

    private interface Resolved {
        /** chat: the resolved chat, or null; definite: a null is an answer (no such channel), not a failure. */
        void run(TLRPC.Chat chat, boolean definite);
    }

    /**
     * The chat with this public username: from the app's own cache, else by asking Telegram (as UserNameResolver
     * does, but without its error bulletin, and telling "no such username" from a failure).
     */
    private static void resolve(int account, String username, Resolved done) {
        final TLObject known = MessagesController.getInstance(account).getUserOrChat(username);
        // The cache is trusted only while what it holds still has that username (a channel can give one up).
        if (known instanceof TLRPC.Chat && !((TLRPC.Chat) known).min // a "min" chat has no access hash to ask with
                && has(ProxyListCards.usernames((TLRPC.Chat) known), username)) {
            done.run((TLRPC.Chat) known, true);
            return;
        }
        if (known instanceof TLRPC.User && has(usernames((TLRPC.User) known), username)) {
            done.run(null, true); // a person or a bot
            return;
        }
        final TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = username;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.TL_contacts_resolvedPeer)) {
                done.run(null, definiteError(error));
                return;
            }
            final TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;
            MessagesController.getInstance(account).putUsers(res.users, false);
            MessagesController.getInstance(account).putChats(res.chats, false);
            MessagesStorage.getInstance(account).putUsersAndChats(res.users, res.chats, false, true);
            TLRPC.Chat chat = null;
            if (res.peer instanceof TLRPC.TL_peerChannel) {
                for (TLRPC.Chat c : res.chats) {
                    if (c.id == res.peer.channel_id) {
                        chat = c;
                        break;
                    }
                }
            }
            done.run(chat, true);
        }), ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    private static boolean has(List<String> usernames, String username) {
        for (String u : usernames) {
            if (u.equalsIgnoreCase(username)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> usernames(TLRPC.User user) {
        final ArrayList<String> out = new ArrayList<>();
        if (!TextUtils.isEmpty(user.username)) {
            out.add(user.username);
        }
        if (user.usernames != null) {
            for (int i = 0; i < user.usernames.size(); i++) {
                final TLRPC.TL_username u = user.usernames.get(i);
                if (u != null && u.active && !TextUtils.isEmpty(u.username)) {
                    out.add(u.username);
                }
            }
        }
        return out;
    }

    /**
     * Whether an error is Telegram's answer about the channel (a bad or unknown username, a private channel), not a
     * failure to ask (no network, a flood wait, a server error): only an answer may take a verdict away.
     */
    private static boolean definiteError(TLRPC.TL_error error) {
        if (error == null || error.text == null) {
            return false;
        }
        if (error.text.startsWith("FLOOD_WAIT") || error.text.startsWith("FLOOD_PREMIUM_WAIT")) {
            return false;
        }
        return error.code == 400 || error.code == 403 || error.code == 406;
    }

    /** A post's text, then the links its entities and its buttons carry (a pinned post may link the list there). */
    static String textWithLinks(TLRPC.Message message) {
        final StringBuilder out = new StringBuilder(message.message != null ? message.message : "");
        if (message.entities != null) {
            for (TLRPC.MessageEntity e : message.entities) {
                if (e instanceof TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url)) {
                    out.append(' ').append(e.url);
                }
            }
        }
        if (message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row : ((TLRPC.TL_replyInlineMarkup) message.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton b : row.buttons) {
                    if (b.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                        final String u = ((TL_keyboard.TL_inlineButtonTypeUrl) b.type).url;
                        if (!TextUtils.isEmpty(u)) {
                            out.append(' ').append(u);
                        }
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * The end of a check. A result for a list that changed meanwhile (removed, another channel or link) is dropped;
     * its own check follows. definite false: the check could not finish, the last verdict stays.
     */
    private void finish(String listId, String channel, String url, String reason, boolean definite) {
        running.remove(listId);
        final ListsState.ListInfo l = ProxyListsStore.get().list(listId);
        if (l == null || !TextUtils.equals(channel, l.providerChannel) || !TextUtils.equals(url, l.sourceValue)) {
            checkIfDue(listId);
            return;
        }
        final long now = System.currentTimeMillis();
        if (definite) {
            CuratorCheck.applyResult(l, channel, url, reason, now);
            FileLog.d("proxy lists: curator check done: " + (reason != null ? "verified (" + reason + ")" : "not verified"));
        } else {
            CuratorCheck.applyFailure(l, channel, url, now);
            FileLog.d("proxy lists: curator check could not finish; again in an hour");
        }
        ProxyListsStore.save();
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyListsUpdated, listId);
    }
}
