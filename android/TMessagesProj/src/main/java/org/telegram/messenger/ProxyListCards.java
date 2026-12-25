package org.telegram.messenger;

import android.text.TextUtils;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.ProxyListAddSheet;
import org.telegram.ui.ProxyListActivity;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyListCard;
import org.telegram.utils.proxy.lists.ProxyListLink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Proxy Lists, M5 part 2 (H11, SPEC §12.1 to §12.3): Proxy List cards in chats, tier A. A text message that carries
 * a list link (in its text or in a URL button) and has no link preview of another link is drawn with a card made from
 * the link alone: the list's name or host, who posted it, and Add Proxy List (Open List once added). The card is a
 * link preview made here and never stored, as MessageObject.getStoryMentionWebpage. Drawing it fetches nothing and
 * checks no proxy (§12.1). A tap opens the add sheet, with the posting channel as the evidence of §12.3.
 */
public final class ProxyListCards {
    private ProxyListCards() {}

    /** The type of the card's link preview: the name SPEC §12.2 gives a server-made one (tier B), made here only. */
    public static final String WEBPAGE_TYPE = "telegram_proxylist";

    /** The link a card is drawn for in this message, or null. */
    public static ProxyListLink linkOf(MessageObject mo) {
        if (mo == null || mo.messageOwner == null || mo.type != MessageObject.TYPE_TEXT || mo.isSponsored()
                || mo.isRestrictedMessage || mo.linksHidden) {
            return null;
        }
        final TLRPC.MessageMedia media = MessageObject.getMedia(mo.messageOwner);
        if (media instanceof TLRPC.TL_messageMediaWebPage && media.webpage instanceof TLRPC.TL_webPage
                && !ProxyListLink.isListLink(media.webpage.url)) {
            return null; // the post's own preview, of another link, stays
        }
        // A server preview of the list link itself is replaced: t.me shows a generic page for it, or Telegram's proxy page
        // when it carries one of the list's proxies (§12.2).
        return ProxyListCard.cardLink(urlsOf(mo.messageOwner));
    }

    /** The links a message carries that may be list links, in order: those in its text, then its URL buttons. */
    static List<String> urlsOf(TLRPC.Message m) {
        final ArrayList<String> out = new ArrayList<>();
        if (m.entities != null && m.message != null) {
            for (int i = 0; i < m.entities.size(); i++) {
                final TLRPC.MessageEntity e = m.entities.get(i);
                String url = null;
                if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                    url = e.url;
                } else if (e instanceof TLRPC.TL_messageEntityUrl && e.offset >= 0 && e.length > 0 && e.offset + e.length <= m.message.length()) {
                    url = m.message.substring(e.offset, e.offset + e.length);
                }
                if (ProxyListCard.mayBeListLink(url)) {
                    out.add(url);
                }
            }
        }
        if (m.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row : ((TLRPC.TL_replyInlineMarkup) m.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton b : row.buttons) {
                    if (b.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                        final String url = ((TL_keyboard.TL_inlineButtonTypeUrl) b.type).url;
                        if (ProxyListCard.mayBeListLink(url)) {
                            out.add(url);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Who posted the message, for the card and for §12.3: the channel it was posted in, or, for a forward, the channel
     * it came from (the server sets that origin; the one who forwards cannot). A person, a group, or a copy without its
     * origin is no one (§12.3: the description or the pinned post can still confirm the list).
     */
    public static ProxyListCard.Poster posterOf(MessageObject mo) {
        if (mo == null || mo.messageOwner == null) {
            return null;
        }
        final TLRPC.Message m = mo.messageOwner;
        final TLRPC.Peer from = m.fwd_from != null ? m.fwd_from.from_id : m.peer_id;
        if (!(from instanceof TLRPC.TL_peerChannel)) {
            return null;
        }
        final TLRPC.Chat chat = MessagesController.getInstance(mo.currentAccount).getChat(from.channel_id);
        if (chat == null || !ChatObject.isChannelAndNotMegaGroup(chat)) {
            return null;
        }
        return new ProxyListCard.Poster(chat.title, usernames(chat));
    }

    /** A chat's active public usernames, its main one first. */
    public static List<String> usernames(TLRPC.Chat chat) {
        final ArrayList<String> out = new ArrayList<>();
        if (chat == null) {
            return out;
        }
        if (!TextUtils.isEmpty(chat.username)) {
            out.add(chat.username);
        }
        if (chat.usernames != null) {
            for (int i = 0; i < chat.usernames.size(); i++) {
                final TLRPC.TL_username u = chat.usernames.get(i);
                if (u != null && u.active && !TextUtils.isEmpty(u.username)) {
                    out.add(u.username);
                }
            }
        }
        return out;
    }

    /** The card, as the link preview ChatMessageCell draws; null if the message gets none. */
    public static TLRPC.WebPage webpage(MessageObject mo) {
        final ProxyListLink link = linkOf(mo);
        if (link == null) {
            return null;
        }
        final TLRPC.TL_webPage w = new TLRPC.TL_webPage();
        w.type = WEBPAGE_TYPE;
        w.url = w.display_url = link.tgLink(); // never shown; the list's link as a bot's button would carry it
        w.site_name = LocaleController.getString(R.string.ProxyListCardSite);
        w.title = ProxyListCard.title(link);
        w.description = description(link, posterOf(mo));
        return w;
    }

    /** "Posted by @channel · host"; the host is left out when it is already the title, the poster when there is none. */
    static String description(ProxyListLink link, ProxyListCard.Poster poster) {
        final String host = ProxyListCard.host(link.value);
        final boolean titledByHost = TextUtils.isEmpty(link.name);
        final String by = postedBy(poster);
        if (by == null) {
            return titledByHost ? null : host;
        }
        return titledByHost || host == null ? by : by + " · " + host;
    }

    /** "Posted by @channel", or by its name when it has no username; null for no poster. */
    public static String postedBy(ProxyListCard.Poster poster) {
        if (poster == null) {
            return null;
        }
        final String who = poster.username() != null ? "@" + poster.username() : poster.title;
        return TextUtils.isEmpty(who) ? null : LocaleController.formatString(R.string.ProxyListPostedBy, who);
    }

    /** The card's button: Open List once the list is added (SPEC §12.1), else Add Proxy List. */
    public static String buttonText(MessageObject mo) {
        final ProxyListLink link = linkOf(mo);
        final boolean added = link != null && ProxyListsController.findList(link) != null;
        return LocaleController.getString(added ? R.string.ProxyListOpen : R.string.ProxyListCardAdd).toUpperCase();
    }

    /** A tap on a card. */
    public static void open(BaseFragment fragment, MessageObject mo) {
        final ProxyListLink link = linkOf(mo);
        if (link != null) {
            open(fragment, link, posterOf(mo));
        }
    }

    /**
     * A link tapped in a message, in its text or as a URL button: handled here, with the post's channel, when it is a
     * list link a card is made for. False otherwise; the usual path opens it then.
     */
    public static boolean openFromMessage(BaseFragment fragment, String url, MessageObject mo) {
        if (fragment == null || fragment.getParentActivity() == null || !ProxyListCard.mayBeListLink(url)) {
            return false;
        }
        final ProxyListLink link = ProxyListCard.cardLink(Collections.singletonList(url));
        if (link == null) {
            return false;
        }
        open(fragment, link, posterOf(mo));
        return true;
    }

    private static void open(BaseFragment fragment, ProxyListLink link, ProxyListCard.Poster poster) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        final ListsState.ListInfo existing = ProxyListsController.findList(link);
        if (existing != null) {
            ProxyListsController.getInstance().notePostedBy(existing.id, poster); // §12.3, for a list the user has
            fragment.presentFragment(new ProxyListActivity(existing.id)); // Open List (§12.1)
            return;
        }
        ProxyListAddSheet.show(fragment, link, poster);
    }
}
