package org.cryptogram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * The latest posts of the user's channels, newest first. Only shows: nothing is stored, marked as read or counted as a view,
 * links do not work here. A tap opens the post in its channel. Never opens under the spare passcode.
 */
public class FeedActivity extends UniversalFragment {

    private static final int REFRESH = 1;
    private static final int PERIOD = 7 * 24 * 60 * 60, PER_CHANNEL = 20, MAX_CHANNELS = 100, MAX_POSTS = 300, PARALLEL = 3;
    private static final int MAX_TEXT = 700;
    private static final long PATIENCE = 20_000;

    private static class Post {
        MessageObject message; // the first of an album
        CharSequence text;
        int count = 1;
        boolean revealed;

        /** The author's spoiler: a tap shows it. */
        boolean hasSpoiler() {
            return !revealed && message.messageOwner.media != null && message.messageOwner.media.spoiler;
        }

        /** Adult or paid: only Telegram itself, in the channel, decides whether to show it. Follows the user's Telegram settings. */
        boolean isClosed() {
            return message.isHiddenSensitive() || message.needDrawBluredPreview();
        }
    }

    private final ArrayList<Long> queue = new ArrayList<>();
    private final ArrayList<Post> loaded = new ArrayList<>();
    private ArrayList<Post> posts = new ArrayList<>();
    private int generation, running, failed;
    private int subscribed, fresh; // channels: all, and with posts in the period
    private String reason; // why the last one failed
    private boolean loading;
    private FlagSecureReason flagSecure;

    @Override
    public boolean onFragmentCreate() {
        if (Duress.isActive()) {
            return false;
        }
        reload();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        generation++; // late answers are dropped
        if (flagSecure != null) {
            flagSecure.detach();
        }
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        listView.setSections();
        if (flagSecure != null) {
            flagSecure.detach();
        }
        flagSecure = new FlagSecureReason(getParentActivity().getWindow(), this::hasProtected);
        return view;
    }

    /** A channel may forbid copying: Telegram allows no screenshots there, so none here either. */
    private boolean hasProtected() {
        for (Post post : posts) {
            if (getMessagesController().isPeerNoForwards(post.message.getDialogId()) || post.message.messageOwner.noforwards) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (flagSecure != null) {
            flagSecure.attach();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (flagSecure != null) {
            flagSecure.detach();
        }
    }

    @Override
    protected CharSequence getTitle() {
        return "Лента каналов";
    }

    // ---- loading: main thread, except for parse() ----

    private void reload() {
        final int current = ++generation;
        loading = true;
        running = failed = 0;
        reason = null;
        queue.clear();
        loaded.clear();
        waitForDialogs(current, 10);
        AndroidUtilities.runOnUIThread(() -> {
            if (current == generation && loading) {
                failed += running + queue.size();
                reason = "долго нет ответа";
                finish();
            }
        }, PATIENCE);
    }

    /** The list of chats is loaded in parts: more of it is needed if even its end is fresh. */
    private void waitForDialogs(int current, int tries) {
        if (current != generation || !loading) {
            return;
        }
        final MessagesController controller = getMessagesController();
        final int since = getConnectionsManager().getCurrentTime() - PERIOD;
        if (tries > 0 && (loadMore(controller, 0, since) | loadMore(controller, 1, since))) {
            AndroidUtilities.runOnUIThread(() -> waitForDialogs(current, tries - 1), 400);
            return;
        }
        // all of them, the archive too, wherever the list of chats shows them
        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(controller.getAllDialogs());
        dialogs.removeIf(dialog -> dialog == null);
        dialogs.sort((a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
        subscribed = fresh = 0;
        for (TLRPC.Dialog dialog : dialogs) {
            final TLRPC.Chat chat = dialog.id < 0 ? controller.getChat(-dialog.id) : null;
            if (!ChatObject.isChannelAndNotMegaGroup(chat) || ChatObject.isNotInChat(chat) || controller.getRestrictionReason(chat.restriction_reason) != null) {
                continue;
            }
            subscribed++;
            if (dialog.last_message_date > since) {
                fresh++;
                if (queue.size() < MAX_CHANNELS) {
                    queue.add(dialog.id);
                }
            }
        }
        next(current, since);
    }

    /** True if it is worth waiting for more chats of this folder (1 is the archive). */
    private static boolean loadMore(MessagesController controller, int folder, int since) {
        final ArrayList<TLRPC.Dialog> dialogs = controller.getDialogs(folder);
        final boolean fromCache = !controller.isDialogsEndReached(folder);
        if (!fromCache && controller.isServerDialogsEndReached(folder) || !dialogs.isEmpty() && dialogs.get(dialogs.size() - 1).last_message_date <= since) {
            return false;
        }
        controller.loadDialogs(folder, -1, 100, fromCache); // does nothing while it is already loading
        return true;
    }

    /** A few channels at a time: Telegram slows down those who ask for everything at once. */
    private void next(int current, int since) {
        while (running < PARALLEL && !queue.isEmpty()) {
            final long dialogId = queue.remove(0);
            final TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = getMessagesController().getInputPeer(dialogId);
            req.limit = PER_CHANNEL;
            running++;
            final int id = getConnectionsManager().sendRequest(req, (response, error) -> {
                ArrayList<Post> parsed = null;
                try {
                    if (response instanceof TLRPC.messages_Messages) {
                        parsed = parse(((TLRPC.messages_Messages) response).messages, dialogId, since);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
                final ArrayList<Post> result = parsed;
                AndroidUtilities.runOnUIThread(() -> {
                    if (current != generation || !loading) {
                        return;
                    }
                    running--;
                    if (result != null) {
                        loaded.addAll(result);
                    } else {
                        failed++;
                        reason = error != null && error.text != null ? error.text : "ответ не разобран";
                        if (error != null && error.text != null && error.text.startsWith("FLOOD_WAIT")) {
                            failed += queue.size();
                            queue.clear();
                        }
                    }
                    next(current, since);
                });
            }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
            getConnectionsManager().bindRequestToGuid(id, classGuid);
        }
        if (running == 0) {
            finish();
        }
    }

    private void finish() {
        loading = false;
        loaded.sort((a, b) -> {
            final int byDate = Integer.compare(b.message.messageOwner.date, a.message.messageOwner.date);
            return byDate != 0 ? byDate : Integer.compare(b.message.getId(), a.message.getId());
        });
        posts = new ArrayList<>(loaded.subList(0, Math.min(loaded.size(), MAX_POSTS)));
        loaded.clear();
        update();
    }

    private void update() {
        if (flagSecure != null) {
            flagSecure.invalidate();
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(false);
        }
    }

    private ArrayList<Post> parse(ArrayList<TLRPC.Message> messages, long dialogId, int since) {
        final ArrayList<Post> result = new ArrayList<>();
        final HashMap<Long, Post> albums = new HashMap<>();
        for (TLRPC.Message message : messages) {
            if (!(message instanceof TLRPC.TL_message) || message.date <= since || MessageObject.getDialogId(message) != dialogId
                    || getMessagesController().getRestrictionReason(message.restriction_reason) != null) {
                continue;
            }
            message.dialog_id = dialogId;
            final MessageObject object;
            try {
                object = new MessageObject(currentAccount, message, false, false);
            } catch (Exception e) {
                FileLog.e(e); // one bad post must not take the whole channel away
                continue;
            }
            final CharSequence text = text(message);
            Post post = message.grouped_id != 0 ? albums.get(message.grouped_id) : null;
            if (post == null) {
                post = new Post();
                result.add(post);
                if (message.grouped_id != 0) {
                    albums.put(message.grouped_id, post);
                }
            } else {
                post.count++;
            }
            post.message = object; // they come from the newest to the oldest
            if (!TextUtils.isEmpty(text)) {
                post.text = text;
            }
        }
        return result;
    }

    /** Plain text; what the author has hidden stays hidden. */
    private static CharSequence text(TLRPC.Message message) {
        if (TextUtils.isEmpty(message.message)) {
            return null;
        }
        final StringBuilder text = new StringBuilder(message.message);
        for (TLRPC.MessageEntity entity : message.entities) {
            if (entity instanceof TLRPC.TL_messageEntitySpoiler) {
                for (int i = Math.max(0, entity.offset), end = Math.min(text.length(), entity.offset + entity.length); i < end; i++) {
                    if (!Character.isWhitespace(text.charAt(i))) {
                        text.setCharAt(i, '▒');
                    }
                }
            }
        }
        if (text.length() > MAX_TEXT) {
            text.setLength(Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT);
            text.append('…');
        }
        return text.toString().trim();
    }

    // ---- list ----

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(REFRESH, loading ? "Загружаю…" : "Обновить"));
        String note = "Посты ваших каналов за неделю, до " + PER_CHANNEL + " из каждого. Нажмите на пост, чтобы открыть его в канале.";
        if (!loading) {
            note += "\n\nНайдено каналов: " + subscribed + ", из них писали за неделю: " + fresh + ".";
        }
        if (!loading && failed > 0) {
            note = "Не ответили каналы: " + failed + " (" + reason + "). Попробуйте обновить чуть позже.\n\n" + note;
        } else if (!loading && posts.isEmpty()) {
            note = "Новых постов нет.\n\n" + note;
        }
        items.add(UItem.asShadow(note));
        for (Post post : posts) {
            items.add(Cell.Factory.of(post));
            items.add(UItem.asShadow(null));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == REFRESH) {
            if (!loading) {
                reload();
                update();
            }
        } else if (item.object instanceof Post) {
            final Post post = (Post) item.object;
            if (post.hasSpoiler() && !post.isClosed() && view instanceof Cell && ((Cell) view).isPicture(y)) {
                post.revealed = true;
                ((Cell) view).set(post);
                return;
            }
            final MessageObject message = post.message;
            final Bundle args = new Bundle();
            args.putLong("chat_id", -message.getDialogId());
            args.putInt("message_id", message.getId());
            if (getMessagesController().checkCanOpenChat(args, this)) {
                presentFragment(new ChatActivity(args));
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private static class Cell extends LinearLayout {

        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final BackupImageView avatar, picture;
        private final TextView title, time, text, label;
        private final int account;
        private final Theme.ResourcesProvider resourcesProvider;

        Cell(Context context, int account, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.account = account;
            this.resourcesProvider = resourcesProvider;
            setOrientation(VERTICAL);
            setPadding(dp(16), dp(12), dp(16), dp(14));

            final LinearLayout top = new LinearLayout(context);
            avatar = new BackupImageView(context);
            avatar.setRoundRadius(dp(20));
            top.addView(avatar, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));
            final LinearLayout names = new LinearLayout(context);
            names.setOrientation(VERTICAL);
            title = textView(16);
            title.setTypeface(AndroidUtilities.bold());
            title.setSingleLine(true);
            time = textView(14);
            names.addView(title);
            names.addView(time);
            top.addView(names, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));
            addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            picture = new BackupImageView(context);
            picture.setRoundRadius(dp(10));
            addView(picture, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 0, 10, 0, 0));
            label = textView(14);
            addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            text = textView(Math.max(16, org.telegram.messenger.SharedConfig.fontSize)); // the size chosen for messages
            text.setMaxLines(12);
            addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        private TextView textView(int size) {
            final TextView view = new TextView(getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            view.setEllipsize(TextUtils.TruncateAt.END);
            return view;
        }

        void set(Post post) {
            final MessageObject message = post.message;
            final TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-message.getDialogId());
            avatarDrawable.setInfo(chat);
            avatar.setForUserOrChat(chat, avatarDrawable);
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            title.setText(chat == null ? "" : chat.title);
            time.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
            time.setText(LocaleController.formatDateAudio(message.messageOwner.date, true));

            final boolean closed = post.isClosed(), spoiler = post.hasSpoiler();
            final boolean shown = setPicture(message, closed || spoiler);
            picture.setVisibility(shown ? VISIBLE : GONE);
            if (!shown) {
                picture.setImageDrawable(null);
            }

            final boolean media = !(MessageObject.getMedia(message.messageOwner) == null || MessageObject.getMedia(message.messageOwner) instanceof TLRPC.TL_messageMediaEmpty || message.isWebpage());
            String what = null;
            if (closed) {
                what = "Скрыто Telegram, откройте пост";
            } else if (spoiler) {
                what = shown ? "Скрыто автором, нажмите на картинку" : "Скрыто автором, откройте пост";
            } else if (post.count > 1) {
                what = "Альбом: " + post.count;
            } else if (message.isVideo()) {
                what = "Видео";
            } else if ((media || TextUtils.isEmpty(post.text)) && !shown && message.messageText != null) {
                // what it is, without the text: that is below
                what = TextUtils.isEmpty(post.text) ? message.messageText.toString() : "Вложение";
            }
            label.setVisibility(what == null ? GONE : VISIBLE);
            label.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
            label.setText(what);

            text.setVisibility(TextUtils.isEmpty(post.text) ? GONE : VISIBLE);
            text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            text.setText(post.text == null ? "" : Emoji.replaceEmoji(post.text, text.getPaint().getFontMetricsInt(), false));
        }

        /** The picture together with the line under it. */
        boolean isPicture(float y) {
            return picture.getVisibility() == VISIBLE && y >= picture.getTop() && y <= Math.max(picture.getBottom(), label.getBottom());
        }

        /** Videos are never loaded, only their still picture; big photos follow the user's auto-download settings. */
        private boolean setPicture(MessageObject message, boolean hidden) {
            if (message.photoThumbs == null || !(message.isPhoto() || message.isVideo() || message.isGif() || message.isWebpage())) {
                return false;
            }
            final TLRPC.PhotoSize small = FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, 320, false, null, true);
            TLRPC.PhotoSize big = message.isPhoto() && DownloadController.getInstance(account).canDownloadMedia(message)
                    ? FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, AndroidUtilities.getPhotoSize(), false, null, true) : null;
            if (big == null) {
                big = small;
            }
            if (big == null || big.w <= 0 || big.h <= 0) {
                return false;
            }
            final int width = Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - dp(56);
            final int height = (int) (width * Math.max(0.4f, Math.min(1.2f, big.h / (float) big.w)));
            picture.getLayoutParams().height = height;
            picture.requestLayout();
            final ColorDrawable empty = new ColorDrawable(Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider));
            if (hidden) {
                // the tiny blurred thumbnail that comes with the post, nothing is loaded
                picture.setImageDrawable(message.strippedThumb != null ? message.strippedThumb : empty);
                return true;
            }
            final String filter = (int) (width / AndroidUtilities.density) + "_" + (int) (height / AndroidUtilities.density);
            picture.setImage(ImageLocation.getForObject(big, message.photoThumbsObject), filter,
                    small == null || small == big ? null : ImageLocation.getForObject(small, message.photoThumbsObject), filter + "_b",
                    empty, null, null, 0, message);
            return true;
        }

        public static class Factory extends UItem.UItemFactory<Cell> {
            static { setup(new Factory()); }

            /** Items are made only here: the call is what runs the setup above, a mere Factory.class does not. */
            static UItem of(Post post) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.object = post;
                return item;
            }

            @Override
            public Cell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new Cell(context, currentAccount, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((Cell) view).set((Post) item.object);
            }
        }
    }
}
