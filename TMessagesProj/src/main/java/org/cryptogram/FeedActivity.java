package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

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
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FeedRefreshLayout;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * The latest posts of the user's channels and of the chosen bookmarks, newest first. Only shows: nothing is stored, marked as read or counted as a view,
 * links do not work here. A tap opens the post in its channel. Never opens under the spare passcode.
 * News of the chosen web sites lie among the posts, see {@link Rss}; a tap opens them in the browser.
 * Kept on the phone: the channels the user has taken out of the feed and the place where the reading stopped.
 */
public class FeedActivity extends UniversalFragment {

    private static final int REFRESH = 1, CHANNELS = 2, SITES = 3;
    private static final int PERIOD = 2 * 24 * 60 * 60, MAX_CHANNELS = 100, PARALLEL = 3;
    /** Telegram gives at most 100 at once. The other two are only there so that a broken or mad channel cannot fill the memory. */
    private static final int PAGE = 100, MAX_PAGES = 10, MAX_POSTS = 5000;
    private static final int MAX_TEXT = 8000, SHORT_TEXT = 500, SHORT_LINES = 12, WORTH_HIDING = 120;
    private static final int TOP_ITEMS = 6; // the button to the top is not needed there
    private static final int FIRST_POST = 4; // above it: three buttons and the note
    private static final long PATIENCE = 20_000, EVERY = 10 * 60_000;

    private static class Post {
        MessageObject message; // the first of an album; null if this is from a site
        Rss.Item item; // from a site
        CharSequence text;
        int count = 1;
        boolean revealed, expanded;

        long dialogId() {
            return item != null ? item.site.id() : message.getDialogId();
        }

        int id() {
            return item != null ? item.id : message.getId();
        }

        int date() {
            return item != null ? item.date : message.messageOwner.date;
        }

        /** The author's spoiler: a tap shows it. */
        boolean hasSpoiler() {
            return item == null && !revealed && message.messageOwner.media != null && message.messageOwner.media.spoiler;
        }

        /** Adult or paid: only Telegram itself, in the channel, decides whether to show it. Follows the user's Telegram settings. */
        boolean isClosed() {
            return item == null && (message.isHiddenSensitive() || message.needDrawBluredPreview());
        }
    }

    private final ArrayList<Long> queue = new ArrayList<>();
    private final ArrayList<Post> loaded = new ArrayList<>();
    private ArrayList<Post> posts = new ArrayList<>();
    private int generation, running, failed;
    private int subscribed, fresh; // channels: all, and with posts in the period
    private String reason; // why the last one failed
    private final HashSet<Long> waiting = new HashSet<>(); // channels that have not answered in full
    private final Runnable auto = this::renew;
    private boolean quiet; // the feed renews itself: nothing on the screen shows it
    private long renewed; // when the last loading ended
    private FeedRefreshLayout pull;
    private boolean loading;
    private long answered; // when the last answer came
    private boolean toPlace = true; // after the first loading go to where the reading stopped
    private int newer; // posts that came since then and are not seen yet
    private long seen; // the date of the newest post that is seen
    private HashSet<String> hidden;
    private java.util.Set<Long> marks; // bookmarks in the feed, see Bookmarks
    private ArrayList<Rss.Site> sites;
    private int silent; // sites that have not answered yet
    private final HashSet<Long> removed = new HashSet<>(); // bookmarks and sites taken out while the feed was loading
    private TextView topButton;
    private FlagSecureReason flagSecure;

    @Override
    public boolean onFragmentCreate() {
        if (Duress.isActive()) {
            return false;
        }
        hidden = Extras.feedHidden(currentAccount);
        marks = Bookmarks.inFeed(currentAccount);
        sites = Rss.inFeed(currentAccount);
        reload();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        generation++; // late answers are dropped
        AndroidUtilities.cancelRunOnUIThread(auto);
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

        topButton = new TextView(context);
        topButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        topButton.setTypeface(AndroidUtilities.bold());
        topButton.setGravity(Gravity.CENTER);
        topButton.setPadding(dp(20), 0, dp(20), 0);
        topButton.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
        topButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(24), getThemedColor(Theme.key_featuredStickers_addButton), getThemedColor(Theme.key_featuredStickers_addButtonPressed)));
        topButton.setVisibility(View.GONE);
        topButton.setOnClickListener(v -> {
            newer = 0;
            listView.stopScroll();
            listView.layoutManager.scrollToPositionWithOffset(0, 0);
        });
        contentView.removeView(listView);
        pull = new FeedRefreshLayout(context, listView, getResourceProvider(), this::refresh);
        contentView.addView(pull, 0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        contentView.addView(topButton, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 48, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 16, 16));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                checkTopButton();
            }
        });
        goToPlace();
        return view;
    }

    /** A channel may forbid copying: Telegram allows no screenshots there, so none here either. */
    private boolean hasProtected() {
        for (Post post : posts) {
            if (post.item == null && (getMessagesController().isPeerNoForwards(post.message.getDialogId()) || post.message.messageOwner.noforwards)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        final HashSet<String> now = Extras.feedHidden(currentAccount);
        final java.util.Set<Long> nowMarks = Bookmarks.inFeed(currentAccount);
        final ArrayList<Rss.Site> nowSites = Rss.inFeed(currentAccount);
        if (!now.equals(hidden) || !nowMarks.equals(marks) || !Rss.writeSites(nowSites).equals(Rss.writeSites(sites))) { // changed on the other screens
            sites = nowSites;
            hidden = now;
            marks = nowMarks;
            toPlace = true;
            quiet = false;
            reload();
            update();
        }
        planAuto();
        if (flagSecure != null) {
            flagSecure.attach();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        AndroidUtilities.cancelRunOnUIThread(auto);
        savePlace();
        if (flagSecure != null) {
            flagSecure.detach();
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("feed.title");
    }

    // ---- the place in the feed ----

    private int positionOf(Post post) {
        for (int i = 0; i < listView.adapter.getItemCount(); i++) {
            final UItem item = listView.adapter.getItem(i);
            if (item != null && item.object == post) {
                return i;
            }
        }
        return -1;
    }

    /** The first post on the screen that is not from this channel (0: from any). */
    private Post visiblePost(long except) {
        final int first = listView == null ? -1 : listView.layoutManager.findFirstVisibleItemPosition();
        for (int i = first; i >= 0 && i < listView.adapter.getItemCount(); i++) {
            final UItem item = listView.adapter.getItem(i);
            if (item != null && item.object instanceof Post && ((Post) item.object).dialogId() != except) {
                return (Post) item.object;
            }
        }
        return null;
    }

    private void savePlace() {
        if (loading && !quiet || toPlace || posts.isEmpty() || listView == null) {
            return; // the old one is still right
        }
        final Post post = listView.layoutManager.findFirstVisibleItemPosition() < TOP_ITEMS ? null : visiblePost(0);
        Extras.setFeedPlace(currentAccount, post == null ? null : post.dialogId() + ":" + post.id() + ":" + post.date()
                + ":" + (newer > 0 ? seen : posts.get(0).date()));
    }

    private void goToPlace() {
        if (!toPlace || loading || listView == null) {
            return;
        }
        toPlace = false;
        newer = 0;
        final long[] place = parsePlace(Extras.feedPlace(currentAccount));
        final int index = place == null ? -1 : findPlace(posts, place);
        final int position = index <= 0 ? -1 : positionOf(posts.get(index));
        if (position < 0) {
            return;
        }
        seen = place[3];
        for (Post post : posts) {
            if (post.date() > seen) {
                newer++;
            }
        }
        listView.layoutManager.scrollToPositionWithOffset(position, 0);
        listView.post(this::checkTopButton);
    }

    /** Channel, post, its date, the date of the newest post then. */
    private static long[] parsePlace(String text) {
        final String[] parts = text == null ? new String[0] : text.split(":");
        if (parts.length != 4) {
            return null;
        }
        try {
            final long[] place = new long[4];
            for (int i = 0; i < 4; i++) {
                place[i] = Long.parseLong(parts[i]);
            }
            return place;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** That very post, or the first older one if it is gone; -1 if all of them are newer. */
    private static int findPlace(ArrayList<Post> posts, long[] place) {
        int older = -1;
        for (int i = 0; i < posts.size(); i++) {
            final Post post = posts.get(i);
            if (post.dialogId() == place[0] && post.id() == place[1]) {
                return i;
            }
            if (older < 0 && post.date() <= place[2]) {
                older = i;
            }
        }
        return older;
    }

    private void checkTopButton() {
        if (topButton == null || listView == null) {
            return;
        }
        final boolean visible = listView.layoutManager.findFirstVisibleItemPosition() >= TOP_ITEMS;
        if (visible) {
            final String text = newer > 0 ? "↑ " + t("feed.new", newer) : "↑ " + t("feed.top");
            if (!text.contentEquals(topButton.getText())) {
                topButton.setText(text);
            }
        } else if (!listView.layoutManager.hasPendingScrollPosition()) {
            newer = 0; // the user has come to the top
        }
        topButton.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    // ---- loading: main thread, except for parse() ----

    /** Every ten minutes, only while the feed is on the screen; at once if it was away for longer. */
    private void planAuto() {
        AndroidUtilities.cancelRunOnUIThread(auto);
        if (!isPaused && !loading) {
            AndroidUtilities.runOnUIThread(auto, Math.max(0, renewed + EVERY - SystemClock.elapsedRealtime()));
        }
    }

    private void renew() {
        if (!isPaused && !loading && !Duress.isActive()) {
            quiet = true;
            reload();
        }
    }

    /** By hand: the button or the pull. */
    private void refresh() {
        if (!loading || quiet) {
            savePlace();
            newer = 0;
            quiet = false;
            if (!loading) { // otherwise it is already on the way
                reload();
            }
            update();
        }
    }

    private void reload() {
        final int current = ++generation;
        loading = true;
        running = failed = silent = 0;
        reason = null;
        queue.clear();
        waiting.clear();
        loaded.clear();
        removed.clear();
        answered = SystemClock.elapsedRealtime();
        waitForDialogs(current, 10);
        watch(current, PATIENCE);
    }

    /** Gives up only when nothing has come for a while: many posts may take long. */
    private void watch(int current, long delay) {
        AndroidUtilities.runOnUIThread(() -> {
            if (current != generation || !loading) {
                return;
            }
            final long left = answered + PATIENCE - SystemClock.elapsedRealtime();
            if (left > 0) {
                watch(current, left);
                return;
            }
            failed += running + queue.size() + silent;
            reason = t("feed.noAnswer");
            finish();
        }, delay);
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
        subscribed = fresh = 0;
        final HashSet<Long> own = new HashSet<>();
        for (TLRPC.Dialog dialog : channels(controller)) {
            subscribed++;
            own.add(dialog.id);
            if (hidden.contains(String.valueOf(dialog.id))) {
                continue;
            }
            if (dialog.last_message_date > since) {
                fresh++;
                if (queue.size() < MAX_CHANNELS) {
                    queue.add(dialog.id);
                    waiting.add(dialog.id);
                }
            }
        }
        Bookmarks.load(currentAccount, marks, () -> {
            if (current != generation || !loading) {
                return;
            }
            answered = SystemClock.elapsedRealtime();
            for (long dialogId : marks) {
                if (own.contains(dialogId)) {
                    continue;
                }
                subscribed++;
                if (Bookmarks.isReadable(currentAccount, dialogId)) {
                    queue.add(dialogId);
                    waiting.add(dialogId);
                } else {
                    failed++;
                    reason = t("mark.gone");
                }
            }
            loadSites(current, since);
            next(current, since);
        });
    }

    private void loadSites(int current, int since) {
        silent = sites.size();
        for (Rss.Site site : sites) {
            waiting.add(site.id());
        }
        Rss.loadAll(sites, (site, channel, error) -> {
            if (current != generation || !loading) {
                return;
            }
            answered = SystemClock.elapsedRealtime();
            silent--;
            if (error != null) {
                failed++;
                reason = site.title + ": " + error;
            } else {
                waiting.remove(site.id());
                for (Rss.Item item : channel.items) {
                    if (item.date > since) {
                        item.site = site;
                        final Post post = new Post();
                        post.item = item;
                        post.text = item.all();
                        loaded.add(post);
                    }
                }
            }
            next(current, since);
        });
    }

    /** The channels the user is subscribed to, the last to post first. */
    private static ArrayList<TLRPC.Dialog> channels(MessagesController controller) {
        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(controller.getAllDialogs());
        dialogs.removeIf(dialog -> {
            final TLRPC.Chat chat = dialog != null && dialog.id < 0 ? controller.getChat(-dialog.id) : null;
            return !ChatObject.isChannelAndNotMegaGroup(chat) || ChatObject.isNotInChat(chat) || controller.getRestrictionReason(chat.restriction_reason) != null;
        });
        dialogs.sort((a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
        return dialogs;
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
            running++;
            load(current, since, dialogId, new ArrayList<>(), 0, 1);
        }
        if (running == 0 && silent == 0) {
            finish();
        }
    }

    /** Page after page, back to the beginning of the period. All pages are parsed together: an album may lie on two of them. */
    private void load(int current, int since, long dialogId, ArrayList<TLRPC.Message> messages, int offset, int page) {
        final TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = getMessagesController().getInputPeer(dialogId);
        req.offset_id = offset;
        req.limit = PAGE;
        final int id = getConnectionsManager().sendRequest(req, (response, error) -> {
            int older = 0;
            ArrayList<Post> parsed = null;
            final boolean answer = response instanceof TLRPC.messages_Messages;
            try {
                if (answer) {
                    final ArrayList<TLRPC.Message> received = ((TLRPC.messages_Messages) response).messages;
                    messages.addAll(received);
                    older = page < MAX_PAGES ? nextOffset(received, since, offset) : 0;
                }
                if (older == 0) {
                    parsed = parse(messages, dialogId, since); // after an error: what has come before it
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            final int next = older;
            final ArrayList<Post> result = parsed;
            AndroidUtilities.runOnUIThread(() -> {
                if (current != generation || !loading) {
                    return;
                }
                answered = SystemClock.elapsedRealtime();
                if (next != 0) {
                    load(current, since, dialogId, messages, next, page + 1);
                    return;
                }
                running--;
                if (result != null) {
                    loaded.addAll(result);
                    if (!result.isEmpty() && Bookmarks.isSecret(currentAccount, dialogId)) {
                        fresh++;
                    }
                }
                if (answer && result != null) {
                    waiting.remove(dialogId);
                } else {
                    failed++;
                    reason = error != null && error.text != null ? error.text : t("feed.badAnswer");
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

    /** From which post to ask for older ones; 0 if this page has reached the beginning of the period or of the channel. */
    private static int nextOffset(ArrayList<TLRPC.Message> page, int since, int offset) {
        if (page.size() < PAGE) {
            return 0;
        }
        final TLRPC.Message last = page.get(page.size() - 1);
        return last.date > since && last.id > 0 && (offset == 0 || last.id < offset) ? last.id : 0;
    }

    private void finish() {
        if (listView != null && !isPaused && listView.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
            // not under the finger
            final int current = generation;
            answered = SystemClock.elapsedRealtime();
            AndroidUtilities.runOnUIThread(() -> {
                if (current == generation && loading) {
                    finish();
                }
            }, 300);
            return;
        }
        keepOld(posts, loaded, waiting, getConnectionsManager().getCurrentTime() - PERIOD);
        loaded.removeIf(post -> hidden.contains(String.valueOf(post.dialogId())) || removed.contains(post.dialogId())); // taken out while it was loading
        loaded.sort((a, b) -> {
            final int byDate = Integer.compare(b.date(), a.date());
            return byDate != 0 ? byDate : Integer.compare(b.id(), a.id());
        });
        final ArrayList<Post> renewedPosts = new ArrayList<>(loaded.subList(0, Math.min(loaded.size(), MAX_POSTS)));
        loaded.clear();

        // the post that is being read stays where it is
        final int first = listView == null || toPlace || posts.isEmpty() ? -1 : listView.layoutManager.findFirstVisibleItemPosition();
        final Post reading = first < FIRST_POST ? null : visiblePost(0);
        final View view = reading == null ? null : listView.layoutManager.findViewByPosition(positionOf(reading));
        final int top = view == null ? 0 : view.getTop() - listView.getPaddingTop();
        if (newer == 0 && !posts.isEmpty()) {
            seen = posts.get(0).date();
        }

        loading = quiet = false;
        renewed = SystemClock.elapsedRealtime();
        posts = renewedPosts;
        update();
        if (reading != null && !posts.isEmpty()) {
            final int index = findPlace(posts, new long[] {reading.dialogId(), reading.id(), reading.date()});
            newer = 0;
            for (Post post : posts) {
                if (post.date() > seen) {
                    newer++;
                }
            }
            listView.layoutManager.scrollToPositionWithOffset(positionOf(posts.get(index < 0 ? posts.size() - 1 : index)), top);
            listView.post(this::checkTopButton);
        }
        goToPlace();
        if (pull != null) {
            pull.setRefreshing(false);
        }
        planAuto();
    }

    /** What the user has opened stays open, and a channel that has not answered keeps the posts it had. */
    private static void keepOld(ArrayList<Post> old, ArrayList<Post> loaded, HashSet<Long> waiting, int since) {
        final HashMap<String, Post> now = new HashMap<>();
        for (Post post : loaded) {
            now.put(post.dialogId() + ":" + post.id(), post);
        }
        for (Post post : old) {
            final Post same = now.get(post.dialogId() + ":" + post.id());
            if (same != null) {
                same.revealed |= post.revealed;
                same.expanded |= post.expanded;
            } else if (waiting.contains(post.dialogId()) && post.date() > since) {
                loaded.add(post);
            }
        }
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

    /** The beginning of a long text; the same object if it is short enough. */
    private static CharSequence shorten(CharSequence text) {
        int end = Math.min(text.length(), SHORT_TEXT);
        for (int i = 0, lines = 0; i < end; i++) {
            if (text.charAt(i) == '\n' && ++lines == SHORT_LINES) {
                end = i;
            }
        }
        if (text.length() - end < WORTH_HIDING) {
            return text;
        }
        for (int i = end; i > end - 40 && i > 0; i--) {
            if (Character.isWhitespace(text.charAt(i))) { // not in the middle of a word
                end = i;
                break;
            }
        }
        if (Character.isLowSurrogate(text.charAt(end)) && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.subSequence(0, end).toString().trim() + "…";
    }

    // ---- list ----

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final boolean loading = this.loading && !quiet;
        items.add(UItem.asButton(REFRESH, loading ? t("feed.loading") : t("feed.refresh")));
        items.add(UItem.asButton(CHANNELS, t("feed.choose"), hidden.isEmpty() ? t("feed.all") : t("feed.removed", hidden.size())));
        items.add(UItem.asButton(SITES, t("rss.title"), sites.isEmpty() ? "" : String.valueOf(sites.size())));
        String note = t("feed.note") + "\n\n" + t("feed.why");
        if (!loading) {
            note += "\n\n" + t("feed.found", subscribed, fresh);
        }
        if (!loading && failed > 0) {
            note = t("feed.failed", failed, reason) + "\n\n" + note;
        } else if (!loading && posts.isEmpty()) {
            note = t("feed.empty") + "\n\n" + note;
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
            refresh();
        } else if (item.id == CHANNELS) {
            presentFragment(new Channels());
        } else if (item.id == SITES) {
            presentFragment(new Rss.Screen());
        } else if (item.object instanceof Post) {
            final Post post = (Post) item.object;
            if (post.hasSpoiler() && !post.isClosed() && view instanceof Cell && ((Cell) view).isPicture(y)) {
                post.revealed = true;
                ((Cell) view).set(post);
                return;
            }
            if (view instanceof Cell && ((Cell) view).isMore(y)) {
                post.expanded = true;
                ((Cell) view).set(post);
                return;
            }
            if (post.item != null) {
                if (post.item.link != null) {
                    Browser.openUrl(getContext(), post.item.link);
                }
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
        if (!(item.object instanceof Post)) {
            return false;
        }
        final long dialogId = ((Post) item.object).dialogId();
        ItemOptions.makeOptions(this, view).add(R.drawable.msg_cancel, t(((Post) item.object).item != null ? "rss.remove" : "feed.remove"), () -> hide(dialogId)).show();
        return true;
    }

    private void hide(long dialogId) {
        if (listView == null) {
            return;
        }
        final Post next = visiblePost(dialogId);
        final boolean site = dialogId > 0;
        if (site) {
            Rss.setInFeed(currentAccount, dialogId, false);
            sites = Rss.inFeed(currentAccount);
            removed.add(dialogId);
        } else if (Bookmarks.isSecret(currentAccount, dialogId)) {
            Bookmarks.setInFeed(currentAccount, dialogId, false);
            marks = Bookmarks.inFeed(currentAccount);
            removed.add(dialogId);
        } else {
            hidden.add(String.valueOf(dialogId));
            Extras.setFeedHidden(currentAccount, hidden);
        }
        posts.removeIf(post -> post.dialogId() == dialogId);
        update();
        final int position = next == null ? 0 : positionOf(next);
        listView.layoutManager.scrollToPositionWithOffset(Math.max(0, position), 0);
        BulletinFactory.of(this).createSimpleBulletin(R.raw.done, t(site ? "rss.removedToast" : "feed.removedToast")).show();
    }

    /** Which channels are in the feed. The subscriptions themselves are not touched. */
    public static class Channels extends UniversalFragment {

        private static final int ALL = 1, FIRST = 100, FIRST_MARK = 1_000_000;
        private final ArrayList<TLRPC.Dialog> channels = new ArrayList<>();
        private final ArrayList<Long> marks = new ArrayList<>();
        private HashSet<String> hidden;

        @Override
        public boolean onFragmentCreate() {
            if (Duress.isActive()) {
                return false;
            }
            hidden = Extras.feedHidden(currentAccount);
            channels.addAll(channels(getMessagesController()));
            marks.addAll(Bookmarks.all(currentAccount).keySet());
            for (TLRPC.Dialog dialog : channels) {
                marks.remove((Long) dialog.id);
            }
            return super.onFragmentCreate();
        }

        @Override
        public View createView(Context context) {
            View view = super.createView(context);
            listView.setSections();
            return view;
        }

        @Override
        protected CharSequence getTitle() {
            return t("feed.channels");
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            if (!hidden.isEmpty()) {
                items.add(UItem.asButton(ALL, t("feed.showAll")).accent());
            }
            items.add(UItem.asShadow(t("feed.channelsNote")));
            for (int i = 0; i < marks.size(); i++) {
                final Bookmarks.Mark mark = Bookmarks.all(currentAccount).get(marks.get(i));
                if (mark == null) {
                    continue;
                }
                if (i == 0) {
                    items.add(UItem.asHeader(t("mark.title")));
                }
                items.add(UItem.asCheck(FIRST_MARK + i, Bookmarks.title(currentAccount, mark)).setChecked(mark.inFeed));
            }
            if (!marks.isEmpty()) {
                items.add(UItem.asShadow(null));
            }
            for (int i = 0; i < channels.size(); i++) {
                final TLRPC.Chat chat = getMessagesController().getChat(-channels.get(i).id);
                items.add(UItem.asCheck(FIRST + i, chat == null ? "" : chat.title).setChecked(!hidden.contains(String.valueOf(channels.get(i).id))));
            }
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.id == ALL) {
                hidden.clear();
            } else if (item.id >= FIRST_MARK) {
                Bookmarks.setInFeed(currentAccount, marks.get(item.id - FIRST_MARK), !item.checked);
                listView.adapter.update(true);
                return;
            } else if (item.id >= FIRST && item.id - FIRST < channels.size()) {
                final String id = String.valueOf(channels.get(item.id - FIRST).id);
                if (!hidden.remove(id)) {
                    hidden.add(id);
                }
            } else {
                return;
            }
            Extras.setFeedHidden(currentAccount, hidden);
            listView.adapter.update(true);
        }

        @Override
        protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
            return false;
        }
    }

    private static class Cell extends LinearLayout {

        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final BackupImageView avatar, picture;
        private final FrameLayout frame;
        private final TextView title, time, text, label, badge, more;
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
            frame = new FrameLayout(context);
            frame.addView(picture, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            badge = textView(15); // what is behind the still picture
            badge.setTypeface(AndroidUtilities.bold());
            badge.setTextColor(0xFFFFFFFF);
            badge.setPadding(dp(10), dp(5), dp(10), dp(5));
            badge.setBackground(Theme.createRoundRectDrawable(dp(14), 0xA0000000));
            frame.addView(badge, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 8, 0, 8, 8));
            addView(frame, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 0, 10, 0, 0));
            label = textView(14);
            addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            text = textView(Math.max(16, org.telegram.messenger.SharedConfig.fontSize)); // the size chosen for messages
            addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            more = textView(16);
            more.setTypeface(AndroidUtilities.bold());
            more.setText(t("feed.more"));
            more.setPadding(0, dp(10), 0, dp(6));
            addView(more, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        private TextView textView(int size) {
            final TextView view = new TextView(getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            view.setEllipsize(TextUtils.TruncateAt.END);
            return view;
        }

        void set(Post post) {
            if (post.item != null) {
                avatarDrawable.setInfo(post.dialogId(), post.item.site.title, null);
                avatar.setImageDrawable(avatarDrawable);
                title.setText(post.item.site.title);
                frame.setVisibility(GONE);
                label.setVisibility(GONE);
                picture.setImageDrawable(null);
            } else {
                setMessage(post);
            }
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            time.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
            time.setText(LocaleController.formatDateAudio(post.date(), true));
            text.setVisibility(TextUtils.isEmpty(post.text) ? GONE : VISIBLE);
            text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            final CharSequence visible = post.text == null ? "" : post.expanded ? post.text : shorten(post.text);
            more.setVisibility(post.text == null || visible == post.text ? GONE : VISIBLE);
            more.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider));
            text.setText(Emoji.replaceEmoji(visible, text.getPaint().getFontMetricsInt(), false));
        }

        private void setMessage(Post post) {
            final MessageObject message = post.message;
            final TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-message.getDialogId());
            avatarDrawable.setInfo(chat);
            avatar.setForUserOrChat(chat, avatarDrawable);
            title.setText(chat == null ? "" : chat.title);
            final boolean closed = post.isClosed(), spoiler = post.hasSpoiler();
            final boolean shown = setPicture(message, closed || spoiler);
            frame.setVisibility(shown ? VISIBLE : GONE);
            final String kind = message.isGif() ? "GIF" : message.isVideo() ? "▶\uFE0E " + LocaleController.getString(R.string.AttachVideo) + " " + AndroidUtilities.formatShortDuration((int) message.getDuration()) : null;
            badge.setVisibility(kind == null ? GONE : VISIBLE);
            badge.setText(kind);
            if (!shown) {
                picture.setImageDrawable(null);
            }

            final boolean media = !(MessageObject.getMedia(message.messageOwner) == null || MessageObject.getMedia(message.messageOwner) instanceof TLRPC.TL_messageMediaEmpty || message.isWebpage());
            String what = null;
            if (closed) {
                what = t("feed.byTelegram");
            } else if (spoiler) {
                what = shown ? t("feed.byAuthorTap") : t("feed.byAuthor");
            } else if (post.count > 1) {
                what = t("feed.album", post.count);
            } else if (kind != null) {
                what = shown ? null : kind; // it is on the picture
            } else if ((media || TextUtils.isEmpty(post.text)) && !shown && message.messageText != null) {
                // what it is, without the text: that is below
                what = TextUtils.isEmpty(post.text) ? message.messageText.toString() : t("feed.attachment");
            }
            label.setVisibility(what == null ? GONE : VISIBLE);
            label.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
            label.setText(what);
        }

        /** The picture together with the line under it. */
        boolean isPicture(float y) {
            return frame.getVisibility() == VISIBLE && y >= frame.getTop() && y <= Math.max(frame.getBottom(), label.getBottom());
        }

        boolean isMore(float y) {
            return more.getVisibility() == VISIBLE && y >= more.getTop() && y <= more.getBottom() + dp(14);
        }

        /** Videos are never loaded, only their still picture, mostly a small one. Big photos and video covers follow the user's auto-download settings. */
        private boolean setPicture(MessageObject message, boolean hidden) {
            if (message.photoThumbs == null || !(message.isPhoto() || message.isVideo() || message.isGif() || message.isWebpage())) {
                return false;
            }
            final TLRPC.PhotoSize small = FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, 320, false, null, true);
            final DownloadController downloads = DownloadController.getInstance(account);
            final boolean load = message.isPhoto() ? downloads.canDownloadMedia(message)
                    : message.photoThumbsObject instanceof TLRPC.Photo && downloads.canDownloadMedia(DownloadController.AUTODOWNLOAD_TYPE_PHOTO, 0);
            TLRPC.PhotoSize big = load
                    ? FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, AndroidUtilities.getPhotoSize(), false, null, true) : null;
            if (big == null) {
                big = small;
            }
            if (big == null || big.w <= 0 || big.h <= 0) {
                return false;
            }
            final int width = Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - dp(56);
            final int height = (int) (width * Math.max(0.4f, Math.min(1.2f, big.h / (float) big.w)));
            frame.getLayoutParams().height = height;
            frame.requestLayout();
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
