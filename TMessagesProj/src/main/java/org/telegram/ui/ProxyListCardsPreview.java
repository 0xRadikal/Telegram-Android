package org.telegram.ui;

import android.content.Context;
import android.text.style.CharacterStyle;
import android.text.style.URLSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.ProxyListCards;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyListCard;
import org.telegram.utils.proxy.lists.ProxyLink;
import org.telegram.utils.proxy.lists.ProxyListLink;
import org.telegram.utils.proxy.lists.QueryParams;

import java.util.ArrayList;
import java.util.Collections;

/**
 * Debug builds only (BuildVars.DEBUG_PRIVATE_VERSION): Proxy List cards (M5 part 2) drawn by the real ChatMessageCell
 * from made-up posts, before login. Chats need an account, and Telegram's test accounts are disabled, so the emulator
 * tests see the cards here. Opened by tg://debug_proxy_cards?list=<an https list URL>. The posts and channels live
 * in memory only; nothing is sent. A tap does what it does in a chat (ProxyListCards).
 */
public class ProxyListCardsPreview extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    public static final String LINK = "tg://debug_proxy_cards";
    private static final long CHANNEL_ID = 0x7f000001L, GROUP_ID = 0x7f000002L, USER_ID = 0x7f000003L;

    private final String listUrl;
    private final ArrayList<MessageObject> messages = new ArrayList<>();
    private RecyclerListView listView;
    private RecyclerListView.SelectionAdapter adapter;

    /** True for the debug link, in a debug build only (elsewhere the link is not handled here). */
    public static boolean isLink(String link) {
        return BuildVars.DEBUG_PRIVATE_VERSION && link != null && link.regionMatches(true, 0, LINK + "?", 0, LINK.length() + 1);
    }

    /** Opens the screen for the debug link, over the current one. */
    public static void open(String link) {
        if (!isLink(link)) {
            return;
        }
        // The same query as a list link's: its list, checked by the list-link parser.
        final ProxyListLink list = ProxyListCard.cardLink(Collections.singletonList("tg://proxy?" + link.substring(LINK.length() + 1)));
        final BaseFragment last = LaunchActivity.getSafeLastFragment();
        if (list != null && last != null) {
            last.presentFragment(new ProxyListCardsPreview(list.value));
        }
    }

    private ProxyListCardsPreview(String listUrl) {
        this.listUrl = listUrl;
    }

    @Override
    public boolean onFragmentCreate() {
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyListsUpdated);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyListsUpdated);
        super.onFragmentDestroy();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyListsUpdated && adapter != null) {
            for (MessageObject m : messages) {
                m.forceUpdate = true; // Add Proxy List becomes Open List, as in a chat (ChatActivity.updateProxyListCards)
            }
            adapter.notifyDataSetChanged();
        }
    }

    @Override
    public View createView(Context context) {
        Theme.createChatResources(context, false);
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
        actionBar.setTitle("Proxy List cards (debug)");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        buildPosts();

        final FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return false;
            }

            @Override
            public int getItemCount() {
                return messages.size();
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                final ChatMessageCell cell = new ChatMessageCell(parent.getContext(), currentAccount);
                cell.setDelegate(delegate);
                cell.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(cell);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                ((ChatMessageCell) holder.itemView).setMessageObject(messages.get(position), null, false, false, false);
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        return fragmentView = frame;
    }

    private final ChatMessageCell.ChatMessageCellDelegate delegate = new ChatMessageCell.ChatMessageCellDelegate() {
        @Override
        public boolean canPerformActions() {
            return true;
        }

        @Override
        public void didPressInstantButton(ChatMessageCell cell, int type) {
            if (type == ChatMessageCell.INSTANT_BUTTON_TYPE_PROXY_LIST) {
                ProxyListCards.open(ProxyListCardsPreview.this, cell.getMessageObject());
            }
        }

        @Override
        public void didPressUrl(ChatMessageCell cell, CharacterStyle url, boolean longPress) {
            if (!longPress && url instanceof URLSpan) {
                ProxyListCards.openFromMessage(ProxyListCardsPreview.this, ((URLSpan) url).getURL(), cell.getMessageObject());
            }
        }

        @Override
        public void didPressBotButton(ChatMessageCell cell, TL_keyboard.KeyboardButtonProto button) {
            if (button instanceof TL_keyboard.KeyboardInlineButton && ((TL_keyboard.KeyboardInlineButton) button).type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                ProxyListCards.openFromMessage(ProxyListCardsPreview.this,
                        ((TL_keyboard.TL_inlineButtonTypeUrl) ((TL_keyboard.KeyboardInlineButton) button).type).url, cell.getMessageObject());
            }
        }
    };

    /** The made-up posts, each a case the emulator test looks at (ci/emulator/drive.py, scenario m5cards). */
    private void buildPosts() {
        final MessagesController mc = getMessagesController();
        mc.putChat(channel(CHANNEL_ID, "Raydikalx", "Raydikalx", true), true);
        mc.putChat(channel(GROUP_ID, "Proxy chat", "ProxyChatGroup", false), true);
        final ProxyListLink curated = ProxyListLink.ofUrl(listUrl, null);
        // The link Share List Link makes (SPEC §3, REVIEW R177): the list first, its title, then one of its proxies (here
        // the test list's first one, made up and dead), which clients without lists open.
        final String named = ProxyListLink.ofUrl(listUrl, "Curated test")
                .withProxy(ProxyLink.parse("tg://proxy?server=c1.dead.invalid&port=443&secret=dd000000000000000000000000000000c1")).link();
        messages.clear();
        // 1. A channel post with the link in its text: a card, posted by @Raydikalx.
        messages.add(post(1, channelPeer(CHANNEL_ID), "New list, tested every hour: " + named, null));
        // 2. A bot's post with a tg://proxy?list= URL button: a card and the button.
        messages.add(post(2, channelPeer(CHANNEL_ID), "📡 Raydikalx Fast", curated.tgLink()));
        // 3. A forward from the channel in a private chat, in the v2.5 form (no proxy, no name; the build of message 130
        // shared it, and it is still read, never made): titled by the host, posted by @Raydikalx.
        final TLRPC.Message fwd = message(3, userPeer(), "From the channel: https://t.me/proxy?list=" + QueryParams.encode(listUrl), null);
        fwd.fwd_from = new TLRPC.TL_messageFwdHeader();
        fwd.fwd_from.from_id = channelPeer(CHANNEL_ID);
        fwd.fwd_from.date = fwd.date;
        fwd.fwd_from.flags |= 1;
        fwd.flags |= TLRPC.MESSAGE_FLAG_FWD;
        messages.add(new MessageObject(currentAccount, fwd, true, false));
        // 4. In a group: a card, but no one posted it (a group is not a curator).
        messages.add(post(4, channelPeer(GROUP_ID), "In a group: " + named, null));
        // 5. A list the user has (the first URL list): Open List.
        for (ListsState.ListInfo l : new ArrayList<>(ProxyListsStore.get().lists)) {
            if ("url".equals(l.sourceType) && !listUrl.equals(l.sourceValue)) {
                final ProxyListLink yours = ProxyListLink.ofUrl(l.sourceValue, ProxyListsController.displayTitle(l));
                if (yours != null) {
                    messages.add(post(5, channelPeer(CHANNEL_ID), "Already yours: " + yours.link(), null));
                }
                break;
            }
        }
        // 6. A channel source (E1, not yet): a plain link, no card.
        messages.add(post(6, channelPeer(CHANNEL_ID), "Channel source: https://t.me/proxy?list="
                + QueryParams.encode("https://t.me/Raydikalx"), null));
        // 7. Another link: no card.
        messages.add(post(7, channelPeer(CHANNEL_ID), "Read more: https://example.com/about", null));
        // 8. REVIEW R176: the withdrawn form is the link of @proxylist, a username someone bought: no card.
        messages.add(post(8, channelPeer(CHANNEL_ID), "Old form: https://t.me/proxylist?url=" + QueryParams.encode(listUrl), null));
        // 9. One proxy that names its list (its server first): a proxy, not a list, so no card (its sheet offers the
        // whole list).
        messages.add(post(9, channelPeer(CHANNEL_ID), "One proxy: https://t.me/proxy?server=c1.dead.invalid&port=443"
                + "&secret=dd000000000000000000000000000000c1&list=" + QueryParams.encode(listUrl), null));
    }

    private MessageObject post(int id, TLRPC.Peer peer, String text, String buttonUrl) {
        return new MessageObject(currentAccount, message(id, peer, text, buttonUrl), true, false);
    }

    /** A message whose links are found as the server finds them (an entity per link). */
    private TLRPC.Message message(int id, TLRPC.Peer peer, String text, String buttonUrl) {
        final TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = id;
        m.peer_id = peer;
        m.from_id = peer instanceof TLRPC.TL_peerUser ? userPeer() : peer;
        m.post = peer.channel_id == CHANNEL_ID;
        m.date = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
        m.message = text;
        m.media = new TLRPC.TL_messageMediaEmpty();
        m.dialog_id = peer instanceof TLRPC.TL_peerUser ? peer.user_id : -peer.channel_id;
        int start = 0;
        for (String word : text.split(" ", -1)) {
            if (word.startsWith("https://") || word.startsWith("tg://")) {
                final TLRPC.TL_messageEntityUrl e = new TLRPC.TL_messageEntityUrl();
                e.offset = start;
                e.length = word.length();
                m.entities.add(e);
            }
            start += word.length() + 1;
        }
        if (!m.entities.isEmpty()) {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        if (buttonUrl != null) {
            final TL_keyboard.TL_inlineButtonTypeUrl type = new TL_keyboard.TL_inlineButtonTypeUrl();
            type.url = buttonUrl;
            final TL_keyboard.TL_keyboardInlineButton button = new TL_keyboard.TL_keyboardInlineButton();
            button.text = "Add the list";
            button.type = type;
            final TL_keyboard.TL_keyboardInlineButtonRow row = new TL_keyboard.TL_keyboardInlineButtonRow();
            row.buttons.add(button);
            final TLRPC.TL_replyInlineMarkup markup = new TLRPC.TL_replyInlineMarkup();
            markup.rows.add(row);
            m.reply_markup = markup;
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;
        }
        return m;
    }

    private static TLRPC.Chat channel(long id, String title, String username, boolean broadcast) {
        final TLRPC.TL_channel c = new TLRPC.TL_channel();
        c.id = id;
        c.title = title;
        c.username = username;
        c.broadcast = broadcast;
        c.megagroup = !broadcast;
        c.photo = new TLRPC.TL_chatPhotoEmpty();
        return c;
    }

    private static TLRPC.Peer channelPeer(long id) {
        final TLRPC.TL_peerChannel p = new TLRPC.TL_peerChannel();
        p.channel_id = id;
        return p;
    }

    private static TLRPC.Peer userPeer() {
        final TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = USER_ID;
        return p;
    }
}
