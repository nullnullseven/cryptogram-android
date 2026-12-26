package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.os.Bundle;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Public channels that are read without subscribing. The list lies only on this phone, for every user of the app separately.
 * The owner of the channel does not see the reader and the view is not counted; Telegram itself does see which channel this account
 * asks for. Hidden with the spare passcode.
 */
public final class Bookmarks {

    static final int MAX = 100;

    static final class Mark {
        final long channel, hash; // the number of the channel and the pass to it, which Telegram gives to this account
        final String title; // as it was then: the channel itself may not be loaded yet
        final boolean inFeed;

        Mark(long channel, long hash, boolean inFeed, String title) {
            this.channel = channel;
            this.hash = hash;
            this.inFeed = inFeed;
            this.title = title == null ? "" : title;
        }

        String encode() {
            return channel + "|" + hash + "|" + (inFeed ? 1 : 0) + "|" + title.replace('\n', ' ');
        }

        static Mark decode(String line) {
            final String[] parts = line.split("\\|", 4);
            try {
                final long channel = parts.length == 4 ? Long.parseLong(parts[0]) : 0;
                return channel <= 0 ? null : new Mark(channel, Long.parseLong(parts[1]), parts[2].equals("1"), parts[3]);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /** By user, then by dialog id, the latest last. The inner maps are never changed, only replaced: they are read on several threads. */
    private static final ConcurrentHashMap<Long, Map<Long, Mark>> cache = new ConcurrentHashMap<>();

    private Bookmarks() {}

    static Map<Long, Mark> all(int account) {
        final long user = UserConfig.getInstance(account).getClientUserId();
        Map<Long, Mark> marks = cache.get(user);
        if (marks == null) {
            marks = parse(Extras.bookmarks(account));
            cache.put(user, marks);
        }
        return marks;
    }

    static Map<Long, Mark> parse(String text) {
        final Map<Long, Mark> marks = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            final Mark mark = Mark.decode(line);
            if (mark != null) {
                marks.put(-mark.channel, mark);
            }
        }
        return Collections.unmodifiableMap(marks);
    }

    static String write(Collection<Mark> marks) {
        final StringBuilder text = new StringBuilder();
        for (Mark mark : marks) {
            text.append(mark.encode()).append('\n');
        }
        return text.toString();
    }

    private static void save(int account, Map<Long, Mark> marks) {
        cache.put(UserConfig.getInstance(account).getClientUserId(), Collections.unmodifiableMap(marks));
        Extras.setBookmarks(account, write(marks.values()));
    }

    static void forget() {
        cache.clear();
    }

    public static boolean contains(int account, long dialogId) {
        return all(account).containsKey(dialogId);
    }

    static Set<Long> inFeed(int account) {
        final Set<Long> ids = new HashSet<>();
        for (Map.Entry<Long, Mark> mark : all(account).entrySet()) {
            if (mark.getValue().inFeed) {
                ids.add(mark.getKey());
            }
        }
        return ids;
    }

    static void setInFeed(int account, long dialogId, boolean value) {
        final Map<Long, Mark> marks = new LinkedHashMap<>(all(account));
        final Mark mark = marks.get(dialogId);
        if (mark == null) {
            return;
        }
        marks.put(dialogId, new Mark(mark.channel, mark.hash, value, mark.title));
        save(account, marks);
        final HashSet<String> hidden = Extras.feedHidden(account);
        if (value && hidden.remove(String.valueOf(dialogId))) { // taken out while the user was subscribed
            Extras.setFeedHidden(account, hidden);
        }
    }

    static void remove(int account, long dialogId) {
        final Map<Long, Mark> marks = new LinkedHashMap<>(all(account));
        marks.remove(dialogId);
        save(account, marks);
    }

    /** Read without a subscription: no view is counted, and the spare passcode hides all traces of it. */
    public static boolean isSecret(int account, long dialogId) {
        return dialogId < 0 && contains(account, dialogId) && ChatObject.isNotInChat(MessagesController.getInstance(account).getChat(-dialogId));
    }

    // ---- the menu of a channel ----

    public static boolean available(TLRPC.Chat chat) {
        return !Duress.isActive() && ChatObject.isChannelAndNotMegaGroup(chat) && ChatObject.isPublic(chat) && chat.access_hash != 0;
    }

    /** Returns true if the channel is in the list now. */
    public static boolean toggle(BaseFragment fragment, TLRPC.Chat chat) {
        final int account = fragment.getCurrentAccount();
        final long dialogId = -chat.id;
        if (contains(account, dialogId)) {
            remove(account, dialogId);
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, t("mark.removed")).show();
            return false;
        }
        if (all(account).size() >= MAX) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, t("mark.full", MAX)).show();
            return false;
        }
        final Map<Long, Mark> marks = new LinkedHashMap<>(all(account));
        marks.put(dialogId, new Mark(chat.id, chat.access_hash, false, chat.title));
        save(account, marks);
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, t("mark.added"), t("mark.toFeed"), () -> setInFeed(account, dialogId, true)).show();
        return true;
    }

    // ---- the channels themselves ----

    private static boolean isLoaded(MessagesController controller, long dialogId) {
        final TLRPC.Chat chat = controller.getChat(-dialogId);
        return chat != null && !chat.min;
    }

    /** Channels without a subscription are not in the list of chats, so after a start nothing is known about them. Main thread. */
    static void load(int account, Collection<Long> dialogIds, Runnable done) {
        final MessagesController controller = MessagesController.getInstance(account);
        final ArrayList<Mark> missing = new ArrayList<>();
        for (long dialogId : dialogIds) {
            final Mark mark = all(account).get(dialogId);
            if (mark != null && !isLoaded(controller, dialogId)) {
                missing.add(mark);
            }
        }
        request(account, missing, done);
    }

    private static void request(int account, List<Mark> marks, Runnable done) {
        if (marks.isEmpty()) {
            done.run();
            return;
        }
        final TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();
        for (Mark mark : marks) {
            final TLRPC.TL_inputChannel input = new TLRPC.TL_inputChannel();
            input.channel_id = mark.channel;
            input.access_hash = mark.hash;
            req.id.add(input);
        }
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLRPC.messages_Chats) {
                MessagesController.getInstance(account).putChats(((TLRPC.messages_Chats) response).chats, false);
            } else if (marks.size() > 1 && error != null && error.code == 400) {
                // one that is gone must not take the others along
                final int half = marks.size() / 2;
                request(account, marks.subList(0, half), () -> request(account, marks.subList(half, marks.size()), done));
                return;
            }
            done.run();
        }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
    }

    /** Can be read now: exists, is still open to everybody and is allowed here. */
    static boolean isReadable(int account, long dialogId) {
        final MessagesController controller = MessagesController.getInstance(account);
        final TLRPC.Chat chat = controller.getChat(-dialogId);
        return isLoaded(controller, dialogId) && !(chat instanceof TLRPC.TL_channelForbidden) && !chat.kicked && (ChatObject.isPublic(chat) || !ChatObject.isNotInChat(chat))
                && controller.getRestrictionReason(chat.restriction_reason) == null;
    }

    static String title(int account, Mark mark) {
        final TLRPC.Chat chat = MessagesController.getInstance(account).getChat(mark.channel);
        return chat == null || chat.title == null || chat instanceof TLRPC.TL_channelForbidden ? mark.title : chat.title;
    }

    // ---- the list ----

    public static class Screen extends UniversalFragment {

        private static final int FEED = 1, FIRST = 100;
        private final ArrayList<Long> ids = new ArrayList<>();
        private boolean opening;

        @Override
        public boolean onFragmentCreate() {
            return !Duress.isActive() && super.onFragmentCreate();
        }

        @Override
        public View createView(Context context) {
            final View view = super.createView(context);
            listView.setSections();
            return view;
        }

        @Override
        public void onResume() {
            super.onResume();
            update();
        }

        private void update() {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        }

        @Override
        protected CharSequence getTitle() {
            return t("mark.title");
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            final Map<Long, Mark> marks = all(currentAccount);
            ids.clear();
            ids.addAll(marks.keySet());
            Collections.reverse(ids);
            for (int i = 0; i < ids.size(); i++) {
                final Mark mark = marks.get(ids.get(i));
                items.add(UItem.asButton(FIRST + i, title(currentAccount, mark), mark.inFeed ? t("mark.inFeed") : ""));
            }
            items.add(UItem.asShadow((ids.isEmpty() ? t("mark.empty") : t("mark.use")) + "\n\n" + t("mark.note")));
            items.add(UItem.asButton(FEED, R.drawable.msg_channel, t("feed.title")));
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.id == FEED) {
                presentFragment(new FeedActivity());
            } else if (item.id >= FIRST && item.id - FIRST < ids.size()) {
                open(ids.get(item.id - FIRST));
            }
        }

        private void open(long dialogId) {
            if (opening) {
                return;
            }
            opening = true;
            load(currentAccount, Collections.singleton(dialogId), () -> {
                opening = false;
                if (isPaused || isFinishing() || Duress.covered()) {
                    return;
                }
                if (!isReadable(currentAccount, dialogId)) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.error, t("mark.gone")).show();
                    return;
                }
                final Bundle args = new Bundle();
                args.putLong("chat_id", -dialogId);
                if (getMessagesController().checkCanOpenChat(args, this)) {
                    presentFragment(new ChatActivity(args));
                }
            });
        }

        @Override
        protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
            if (item.id < FIRST || item.id - FIRST >= ids.size()) {
                return false;
            }
            final long dialogId = ids.get(item.id - FIRST);
            final Mark mark = all(currentAccount).get(dialogId);
            if (mark == null) {
                return false;
            }
            ItemOptions.makeOptions(this, view)
                    .add(R.drawable.msg_channel, mark.inFeed ? t("feed.remove") : t("mark.toFeed"), () -> {
                        setInFeed(currentAccount, dialogId, !mark.inFeed);
                        update();
                    })
                    .add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true, () -> {
                        remove(currentAccount, dialogId);
                        update();
                    })
                    .show();
            return true;
        }
    }
}
