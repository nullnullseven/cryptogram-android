package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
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
import java.util.List;

public class FeedActivity extends UniversalFragment {

    private static final int REFRESH = 1, CHANNELS = 2, SITES = 3, STOPS = 4, DAYS = 5, STARTS = 6;
    private static final int ALL = 0, FROM_CHANNELS = 1, FROM_SITES = 2, FROM_MARKS = 3, BY_WORDS = 4;
    private static final int DAY = 24 * 60 * 60, MAX_CHANNELS = 100, MAX_STOPS = 2000, PARALLEL = 3, MAX_TRIES = 50;
    private static final int PAGE = 100, MAX_PAGES = 10, MAX_POSTS = 5000;
    private static final int MAX_TEXT = 8000, SHORT_TEXT = 500, SHORT_LINES = 12, WORTH_HIDING = 120;
    private static final int TOP_ITEMS = 9;
    private static final int FIRST_POST = 7;
    private static final long PATIENCE = 20_000;

    private static class Post {
        MessageObject message;
        Rss.Item item;
        CharSequence text;
        String plain;
        final ArrayList<MessageObject> parts = new ArrayList<>();
        int count = 1;
        boolean revealed, expanded;
        FeedActivity feed;
        volatile int picture = -1;
        final HashSet<Integer> loading = new HashSet<>();
        float ratio;
        boolean failed, tapped;

        long dialogId() {
            return item != null ? item.site.id() : message.getDialogId();
        }

        int id() {
            return item != null ? item.id : message.getId();
        }

        int date() {
            return item != null ? item.date : message.messageOwner.date;
        }

        boolean hasAny(ArrayList<String> stops) {
            if (item != null && hasTag(item.tags, stops)) {
                return true;
            }
            if (stops.isEmpty() || text == null) {
                return false;
            }
            for (String stop : stops) {
                if (hasWord(plain(), stop)) {
                    return true;
                }
            }
            return false;
        }

        private String plain() {
            if (plain == null) {
                plain = text == null ? "" : simple(text.toString());
            }
            return plain;
        }

        boolean hasAll(ArrayList<String> words) {
            return hasEvery(plain(), item == null ? null : item.tags, words);
        }

        boolean hasSpoiler() {
            return item == null && !revealed && message.messageOwner.media != null && message.messageOwner.media.spoiler;
        }

        boolean isClosed() {
            return item == null && (message.isHiddenSensitive() || message.needDrawBluredPreview());
        }
    }

    private final ArrayList<Long> queue = new ArrayList<>();
    private final ArrayList<Post> loaded = new ArrayList<>();
    private ArrayList<Post> everything = new ArrayList<>(), posts = new ArrayList<>();
    private ArrayList<String> stops = new ArrayList<>(), starts = new ArrayList<>(), query = new ArrayList<>();
    private boolean searching;
    private int section, stopped, days;
    private LinearLayout tabs;
    private HorizontalScrollView tabsFrame;
    private int generation, running, failed;
    private int subscribed, fresh;
    private String reason;
    private final HashSet<Long> waiting = new HashSet<>();
    private FeedRefreshLayout pull;
    private boolean loading;
    private long answered;
    private boolean toPlace = true;
    private int newer;
    private long seen;
    private int feed;
    private HashSet<String> hidden, chosen;
    private java.util.Set<Long> marks;
    private final HashMap<Integer, ArrayList<Post>> kept = new HashMap<>();
    private ArrayList<Rss.Site> sites;
    private int silent;
    private final HashSet<Long> removed = new HashSet<>();
    private final Pictures pictures = new Pictures();
    private boolean always;
    private TextView topButton;
    private FlagSecureReason flagSecure;

    @Override
    public boolean onFragmentCreate() {
        if (Duress.isActive()) {
            return false;
        }
        feed = Feeds.last(currentAccount);
        read();
        always = Extras.feedPictures(currentAccount);
        reload();
        return super.onFragmentCreate();
    }

    private void read() {
        hidden = Extras.feedHidden(currentAccount);
        chosen = Feeds.chosen(currentAccount, feed);
        marks = Feeds.marks(currentAccount, feed);
        sites = Feeds.sites(currentAccount, feed);
        stops = stops(Extras.feedStops(currentAccount, feed));
        starts = stops(Extras.feedStarts(currentAccount, feed));
        days = Extras.feedDays(currentAccount, feed);
    }

    private boolean shows(long dialogId) {
        final String id = String.valueOf(dialogId);
        return feed == Feeds.GENERAL ? !hidden.contains(id) : chosen.contains(id);
    }

    private void showTitle() {
        if (actionBar == null || actionBar.isSearchFieldVisible()) {
            return;
        }
        final android.graphics.drawable.Drawable arrow = getContext().getResources().getDrawable(R.drawable.ic_arrow_drop_down).mutate();
        arrow.setColorFilter(new android.graphics.PorterDuffColorFilter(getThemedColor(Theme.key_actionBarDefaultTitle), android.graphics.PorterDuff.Mode.SRC_IN));
        actionBar.setTitle(getTitle(), arrow);
        actionBar.getTitleTextView().setOnClickListener(this::chooseFeed);
    }

    private void chooseFeed(View view) {
        final java.util.Map<Integer, String> own = Feeds.own(currentAccount);
        final ItemOptions options = ItemOptions.makeOptions(this, view);
        options.addChecked(feed == Feeds.GENERAL, t("feed.general"), () -> switchTo(Feeds.GENERAL));
        for (java.util.Map.Entry<Integer, String> name : own.entrySet()) {
            options.addChecked(feed == name.getKey(), name.getValue(), () -> switchTo(name.getKey()));
        }
        options.addGap();
        options.add(R.drawable.msg_add, t("feed.add"), () -> {
            if (own.size() >= Feeds.MAX - 1) {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.error, t("feed.full", Feeds.MAX)).show();
            } else {
                askName(Feeds.GENERAL, "");
            }
        });
        if (own.containsKey(feed)) {
            options.add(R.drawable.msg_edit, t("feed.rename"), () -> askName(feed, own.get(feed)));
            options.add(R.drawable.msg_delete, t("feed.delete"), true, this::askDelete);
        }
        options.show();
    }

    private void askName(int renamed, String typed) {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        field.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(getThemedColor(Theme.key_dialogTextGray3));
        field.setCursorColor(getThemedColor(Theme.key_dialogTextBlack));
        field.setHint(t("feed.nameHint"));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(Feeds.MAX_NAME)});
        field.setSingleLine(true);
        field.setBackground(Theme.createEditTextDrawable(context, true));
        field.setText(typed);
        field.setSelection(field.length());
        final FrameLayout frame = new FrameLayout(context);
        frame.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 24, 0, 24, 0));
        final boolean fresh = renamed == Feeds.GENERAL;
        showDialog(new AlertDialog.Builder(context, getResourceProvider()).setTitle(t(fresh ? "feed.add" : "feed.rename")).setMessage(t("feed.nameAsk")).setView(frame)
                .setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
                    AndroidUtilities.hideKeyboard(field);
                    final String name = Feeds.clean(field.getText().toString());
                    if (name.isEmpty() || Feeds.isTaken(currentAccount, name, fresh ? -1 : renamed)) {
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.error, t(name.isEmpty() ? "feed.noName" : "feed.sameName")).show();
                        return;
                    }
                    if (!fresh) {
                        Feeds.rename(currentAccount, renamed, name);
                        showTitle();
                        return;
                    }
                    final int added = Feeds.add(currentAccount, name);
                    if (added != Feeds.GENERAL) {
                        switchTo(added);
                        presentFragment(new Channels(added));
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(field)).create());
    }

    private void askDelete() {
        final int removed = feed;
        final AlertDialog dialog = new AlertDialog.Builder(getParentActivity(), getResourceProvider()).setTitle(t("feed.delete"))
                .setMessage(t("feed.deleteAsk", Feeds.name(currentAccount, removed)))
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    switchTo(Feeds.GENERAL);
                    kept.remove(removed);
                    Feeds.remove(currentAccount, removed);
                    showTitle();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null).create();
        showDialog(dialog);
        dialog.redPositive();
    }

    private void switchTo(int number) {
        if (number == feed || listView == null || !Feeds.exists(currentAccount, number)) {
            return;
        }
        listView.stopScroll();
        if (Feeds.exists(currentAccount, feed)) {
            savePlace();
            kept.put(feed, everything);
        }
        feed = number;
        Feeds.setLast(currentAccount, number);
        read();
        final ArrayList<Post> known = kept.remove(number);
        everything = known == null ? new ArrayList<>() : known;
        everything.removeIf(post -> post.date() <= since());
        section = ALL;
        newer = 0;
        loading = false;
        filter();
        updateTabs();
        showTitle();
        update();
        listView.layoutManager.scrollToPositionWithOffset(0, 0);
        toPlace = true;
        if (!posts.isEmpty()) {
            goToPlace();
        }
        reload();
        update();
        listView.post(this::checkTopButton);
    }

    @Override
    public void onFragmentDestroy() {
        generation++;
        pictures.close();
        if (flagSecure != null) {
            flagSecure.detach();
        }
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        actionBar.setAllowOverlayTitle(false);
        showTitle();
        listView.setSections();
        addSearch();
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
        tabs = new LinearLayout(context);
        tabs.setPadding(dp(8), 0, dp(8), 0);
        tabsFrame = new HorizontalScrollView(context);
        tabsFrame.setFillViewport(true);
        tabsFrame.setHorizontalScrollBarEnabled(false);
        tabsFrame.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
        tabsFrame.addView(tabs, new HorizontalScrollView.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));
        contentView.addView(tabsFrame, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 44, Gravity.TOP));
        updateTabs();
        contentView.addView(topButton, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 48, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 16, 16));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                if (dx == 0 && dy == 0) {
                    recyclerView.post(FeedActivity.this::checkTopButton);
                } else {
                    checkTopButton();
                }
            }
        });
        goToPlace();
        return view;
    }

    private void addSearch() {
        if (searching) {
            searching = false;
            query.clear();
            toPlace = section == ALL;
            filter();
        }
        final ActionBarMenu menu = actionBar.createMenu();
        menu.clearItems();
        final ActionBarMenuItem item = menu.addItem(0, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                savePlace();
                searching = true;
                newer = 0;
                find("");
            }

            @Override
            public void onTextChanged(EditText field) {
                if (searching) {
                    find(field.getText().toString());
                }
            }

            @Override
            public void onSearchCollapse() {
                if (!searching) {
                    return;
                }
                find("");
                searching = false;
                update();
                toPlace = section == ALL;
                goToPlace();
            }
        });
        item.setSearchFieldHint(LocaleController.getString(R.string.Search));
        item.setContentDescription(LocaleController.getString(R.string.Search));
        final EditText field = item.getSearchField();
        field.setImeOptions(field.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
    }

    private void find(String typed) {
        query = words(typed);
        filter();
        update();
        listView.stopScroll();
        listView.layoutManager.scrollToPositionWithOffset(0, 0);
        listView.post(this::checkTopButton);
    }

    private void updateTabs() {
        if (tabs == null) {
            return;
        }
        final boolean shown = !sites.isEmpty() || !marks.isEmpty() || !starts.isEmpty();
        tabsFrame.setVisibility(shown ? View.VISIBLE : View.GONE);
        ((FrameLayout.LayoutParams) pull.getLayoutParams()).topMargin = shown ? dp(44) : 0;
        pull.requestLayout();
        tabs.removeAllViews();
        final String[] names = {t("feed.tabAll"), t("feed.tabChannels"), t("feed.tabSites"), t("mark.title"), t("feed.tabWords")};
        for (int i = ALL; shown && i <= BY_WORDS; i++) {
            if (i == FROM_SITES && sites.isEmpty() || i == FROM_MARKS && marks.isEmpty() || i == BY_WORDS && starts.isEmpty()) {
                continue;
            }
            final int number = i;
            final TextView tab = new TextView(getContext());
            tab.setText(names[i]);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            tab.setTypeface(AndroidUtilities.bold());
            tab.setSingleLine(true);
            tab.setEllipsize(TextUtils.TruncateAt.END);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(10), 0, dp(10), 0);
            tab.setSelected(section == i);
            tab.setTextColor(getThemedColor(section == i ? Theme.key_windowBackgroundWhiteBlueText : Theme.key_windowBackgroundWhiteGrayText2));
            tab.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
            tab.setOnClickListener(v -> choose(number));
            tabs.addView(tab, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, 1f));
        }
    }

    private void choose(int number) {
        listView.stopScroll();
        if (section == number) {
            newer = 0;
            listView.layoutManager.scrollToPositionWithOffset(0, 0);
            return;
        }
        savePlace();
        section = number;
        newer = 0;
        filter();
        updateTabs();
        update();
        listView.layoutManager.scrollToPositionWithOffset(0, 0);
        toPlace = section == ALL;
        goToPlace();
        listView.post(this::checkTopButton);
    }

    private void leaveEmptySection() {
        if (section == FROM_SITES && sites.isEmpty() || section == FROM_MARKS && marks.isEmpty() || section == BY_WORDS && starts.isEmpty()) {
            section = ALL;
            filter();
        }
    }

    private int sectionOf(Post post) {
        return post.item != null ? FROM_SITES : Bookmarks.isSecret(currentAccount, post.dialogId()) ? FROM_MARKS : FROM_CHANNELS;
    }

    private void filter() {
        final ArrayList<Post> chosen = new ArrayList<>();
        stopped = 0;
        for (Post post : everything) {
            post.feed = this;
            if (section == BY_WORDS ? !post.hasAny(starts) : section != ALL && section != sectionOf(post)) {
                continue;
            }
            if (!post.hasAll(query)) {
                continue;
            }
            if (post.hasAny(stops)) {
                stopped++;
            } else {
                chosen.add(post);
            }
        }
        posts = chosen;
    }

    static String simple(String text) {
        return text.replace('İ', 'i').toLowerCase(java.util.Locale.ROOT).replace('ё', 'е').replace('ı', 'i').replace('＃', '#');
    }

    static ArrayList<String> stops(String typed) {
        final ArrayList<String> words = new ArrayList<>();
        for (String word : simple(typed).replaceAll("(?<![\\p{L}\\p{N}_])#\\s*([^\\s#,;،、，；]+)", ",#$1,").split("[,;\\n،、，；]")) {
            final String clean = word.trim().replaceAll("\\s+", " ");
            if (!clean.isEmpty() && !words.contains(clean)) {
                words.add(clean);
            }
        }
        return words;
    }

    private static String bare(String tag) {
        return simple(tag).replaceAll("[^\\p{L}\\p{M}\\p{N}]", "");
    }

    static boolean hasTag(List<String> tags, List<String> stops) {
        for (String stop : stops) {
            final String own = stop.startsWith("#") ? bare(stop) : "";
            for (int i = 0; !own.isEmpty() && i < tags.size(); i++) {
                if (bare(tags.get(i)).startsWith(own)) {
                    return true;
                }
            }
        }
        return false;
    }

    static ArrayList<String> words(String typed) {
        final ArrayList<String> words = new ArrayList<>();
        for (String word : simple(typed).split("[\\s,;،、，；]+")) {
            if (!word.isEmpty() && !word.equals("#") && !words.contains(word)) {
                words.add(word);
            }
        }
        return words;
    }

    static boolean hasEvery(String text, List<String> tags, List<String> words) {
        for (String word : words) {
            if (!hasWord(text, word) && (tags == null || !hasTag(tags, java.util.Collections.singletonList(word.startsWith("#") ? word : "#" + word)))) {
                return false;
            }
        }
        return true;
    }

    static boolean hasWord(String text, String word) {
        final boolean fromStart = Character.isLetterOrDigit(word.charAt(0)) && word.charAt(0) < 0x530;
        for (int at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + 1)) {
            if (!fromStart || at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1))) {
                return true;
            }
        }
        return false;
    }

    private int since() {
        return getConnectionsManager().getCurrentTime() - days * DAY;
    }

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
        if (always != Extras.feedPictures(currentAccount)) {
            always = !always;
            if (listView != null) {
                listView.adapter.notifyDataSetChanged();
            }
        }
        if (!Feeds.exists(currentAccount, feed)) {
            switchTo(Feeds.GENERAL);
        }
        showTitle();
        final HashSet<String> now = Extras.feedHidden(currentAccount), nowChosen = Feeds.chosen(currentAccount, feed);
        final java.util.Set<Long> nowMarks = Feeds.marks(currentAccount, feed);
        final ArrayList<Rss.Site> nowSites = Feeds.sites(currentAccount, feed);
        if (!(feed == Feeds.GENERAL ? now.equals(hidden) : nowChosen.equals(chosen)) || !nowMarks.equals(marks) || !Rss.writeSites(nowSites).equals(Rss.writeSites(sites))) {
            sites = nowSites;
            hidden = now;
            chosen = nowChosen;
            marks = nowMarks;
            leaveEmptySection();
            updateTabs();
            toPlace = true;
            reload();
            update();
        }
        if (flagSecure != null) {
            flagSecure.attach();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        savePlace();
        if (flagSecure != null) {
            flagSecure.detach();
        }
    }

    @Override
    protected CharSequence getTitle() {
        return feed == Feeds.GENERAL && Feeds.own(currentAccount).isEmpty() ? t("feed.title") : Feeds.name(currentAccount, feed);
    }

    private int positionOf(Post post) {
        for (int i = 0; i < listView.adapter.getItemCount(); i++) {
            final UItem item = listView.adapter.getItem(i);
            if (item != null && item.object == post) {
                return i;
            }
        }
        return -1;
    }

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
        if (section != ALL || searching || loading || toPlace || posts.isEmpty() || listView == null || Duress.isActive()) {
            return;
        }
        final Post post = listView.layoutManager.findFirstVisibleItemPosition() < TOP_ITEMS ? null : visiblePost(0);
        Extras.setFeedPlace(currentAccount, feed, post == null ? null : post.dialogId() + ":" + post.id() + ":" + post.date()
                + ":" + (newer > 0 ? seen : posts.get(0).date()));
    }

    private void goToPlace() {
        if (section != ALL || searching || !toPlace || loading || listView == null) {
            return;
        }
        toPlace = false;
        newer = 0;
        final long[] place = parsePlace(Extras.feedPlace(currentAccount, feed));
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
            newer = 0;
        }
        topButton.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void refresh() {
        if (!loading) {
            savePlace();
            newer = 0;
            reload();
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

    private void waitForDialogs(int current, int tries) {
        if (current != generation || !loading) {
            return;
        }
        final MessagesController controller = getMessagesController();
        final int since = since();
        if (tries > 0 && (feed == Feeds.GENERAL || !chosen.isEmpty()) && (loadMore(controller, 0, since) | loadMore(controller, 1, since))) {
            AndroidUtilities.runOnUIThread(() -> waitForDialogs(current, tries - 1), 400);
            return;
        }
        subscribed = fresh = 0;
        final HashSet<Long> own = new HashSet<>();
        for (TLRPC.Dialog dialog : channels(controller)) {
            own.add(dialog.id);
            final boolean shown = shows(dialog.id);
            if (shown || feed == Feeds.GENERAL) {
                subscribed++;
            }
            if (!shown) {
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
        Rss.loadAll(sites, since, (site, channel, error) -> {
            if (current != generation || !loading) {
                return;
            }
            answered = SystemClock.elapsedRealtime();
            silent--;
            if (error != null) {
                failed++;
                reason = site.title + ": " + error;
            } else {
                if (!channel.partial) {
                    waiting.remove(site.id());
                }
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

    private static ArrayList<TLRPC.Dialog> channels(MessagesController controller) {
        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(controller.getAllDialogs());
        dialogs.removeIf(dialog -> {
            final TLRPC.Chat chat = dialog != null && dialog.id < 0 ? controller.getChat(-dialog.id) : null;
            return !ChatObject.isChannelAndNotMegaGroup(chat) || ChatObject.isNotInChat(chat) || controller.getRestrictionReason(chat.restriction_reason) != null;
        });
        dialogs.sort((a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
        return dialogs;
    }

    private static boolean loadMore(MessagesController controller, int folder, int since) {
        final ArrayList<TLRPC.Dialog> dialogs = controller.getDialogs(folder);
        final boolean fromCache = !controller.isDialogsEndReached(folder);
        if (!fromCache && controller.isServerDialogsEndReached(folder) || !dialogs.isEmpty() && dialogs.get(dialogs.size() - 1).last_message_date <= since) {
            return false;
        }
        controller.loadDialogs(folder, -1, 100, fromCache);
        return true;
    }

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
                    parsed = parse(messages, dialogId, since);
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

    private static int nextOffset(ArrayList<TLRPC.Message> page, int since, int offset) {
        if (page.size() < PAGE) {
            return 0;
        }
        final TLRPC.Message last = page.get(page.size() - 1);
        return last.date > since && last.id > 0 && (offset == 0 || last.id < offset) ? last.id : 0;
    }

    private void finish() {
        if (listView != null && !isPaused && listView.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
            final int current = generation;
            answered = SystemClock.elapsedRealtime();
            AndroidUtilities.runOnUIThread(() -> {
                if (current == generation && loading) {
                    finish();
                }
            }, 300);
            return;
        }
        keepOld(everything, loaded, waiting, since());
        loaded.removeIf(post -> post.item == null && !shows(post.dialogId()) || removed.contains(post.dialogId()));
        loaded.sort((a, b) -> {
            final int byDate = Integer.compare(b.date(), a.date());
            return byDate != 0 ? byDate : Integer.compare(b.id(), a.id());
        });
        final ArrayList<Post> renewedPosts = new ArrayList<>(loaded.subList(0, Math.min(loaded.size(), MAX_POSTS)));
        loaded.clear();

        final int first = listView == null || toPlace && section == ALL || posts.isEmpty() ? -1 : listView.layoutManager.findFirstVisibleItemPosition();
        final Post reading = first < FIRST_POST ? null : visiblePost(0);
        final View view = reading == null ? null : listView.layoutManager.findViewByPosition(positionOf(reading));
        final int top = view == null ? 0 : view.getTop() - listView.getPaddingTop();
        if (newer == 0 && !posts.isEmpty()) {
            seen = posts.get(0).date();
        }

        loading = false;
        everything = renewedPosts;
        filter();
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
    }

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
                same.picture = same.item != null && post.item != null && same.item.pictures.equals(post.item.pictures) && post.picture >= 0 ? post.picture : -1;
                same.ratio = same.picture < 0 ? 0 : post.ratio;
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
                FileLog.e(e);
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
            post.message = object;
            post.parts.add(object);
            if (!TextUtils.isEmpty(text)) {
                post.text = text;
            }
        }
        return result;
    }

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
            if (Character.isWhitespace(text.charAt(i))) {
                end = i;
                break;
            }
        }
        if (Character.isLowSurrogate(text.charAt(end)) && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.subSequence(0, end).toString().trim() + "…";
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (searching) {
            items.add(UItem.asShadow(loading ? t("feed.loading") : t("feed.foundPosts", posts.size())));
            addPosts(items);
            return;
        }
        items.add(UItem.asButton(REFRESH, loading ? t("feed.loading") : t("feed.refresh")));
        items.add(UItem.asButton(CHANNELS, t("feed.choose"), feed != Feeds.GENERAL ? loading ? "" : String.valueOf(subscribed) : hidden.isEmpty() ? t("feed.all") : t("feed.removed", hidden.size())));
        items.add(UItem.asButton(SITES, t("rss.title"), sites.isEmpty() ? "" : String.valueOf(sites.size())));
        items.add(UItem.asButton(STOPS, t("feed.stops"), stops.isEmpty() ? "" : loading ? String.valueOf(stops.size()) : t("feed.stopped", stopped)));
        items.add(UItem.asButton(STARTS, t("feed.starts"), starts.isEmpty() ? "" : String.valueOf(starts.size())));
        items.add(UItem.asButton(DAYS, t("feed.days"), daysText(days)));
        String note = t("feed.note");
        if (!loading) {
            note += "\n\n" + t("feed.found", subscribed, fresh);
        }
        if (!loading && failed > 0) {
            note = t("feed.failed", failed, reason) + "\n\n" + note;
        } else if (!loading && posts.isEmpty()) {
            note = t(feed != Feeds.GENERAL && chosen.isEmpty() ? "feed.pickFirst" : "feed.empty") + "\n\n" + note;
        }
        items.add(UItem.asShadow(note));
        addPosts(items);
    }

    private void addPosts(ArrayList<UItem> items) {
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
            presentFragment(new Channels(feed));
        } else if (item.id == SITES) {
            presentFragment(new Rss.Screen(feed));
        } else if (item.id == STOPS) {
            askWords(false);
        } else if (item.id == STARTS) {
            askWords(true);
        } else if (item.id == DAYS) {
            final ItemOptions options = ItemOptions.makeOptions(this, view);
            for (int number : new int[]{1, 2, 7}) {
                options.addChecked(number == days, daysText(number), () -> setDays(number));
            }
            options.show();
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
            if (post.item != null && !post.item.pictures.isEmpty() && view instanceof Cell) {
                final Cell cell = (Cell) view;
                final int size = post.item.pictures.size(), arrow = size > 1 ? cell.arrowAt(x) : 0;
                if (cell.isPicture(y) && arrow == 0) {
                    if (post.picture >= 0 && post.picture < size && pictures.ready(post.item.pictures.get(post.picture)) != null) {
                        showDialog(new PictureViewer(getParentActivity(), pictures, post.item.pictures, post.picture, Cell.width()));
                    }
                    return;
                }
                if (cell.isShow(y) || cell.isPicture(y)) {
                    post.picture = cell.isShow(y) ? Math.max(0, post.picture) : (post.picture + arrow + size) % size;
                    post.tapped = true;
                    post.failed = false;
                    cell.set(post);
                    return;
                }
            }
            if (post.item != null) {
                if (post.item.link != null) {
                    Browser.openUrl(getContext(), post.item.link, true, false);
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
        final Post chosen = (Post) item.object;
        final long dialogId = chosen.dialogId();
        ItemOptions.makeOptions(this, view).addIf(canSave(chosen), R.drawable.msg_saved, t("feed.save"), () -> save(chosen)).addIf(canCopy(chosen), R.drawable.msg_copy, t("feed.select"), () -> select(chosen)).add(R.drawable.msg_cancel, t(((Post) item.object).item != null ? "rss.remove" : "feed.remove"), () -> hide(dialogId)).show();
        return true;
    }

    private static String daysText(int number) {
        return number == 7 ? t("feed.week") : t(number == 1 ? "feed.day" : "feed.twoDays");
    }

    private void setDays(int number) {
        if (number == days) {
            return;
        }
        savePlace();
        days = number;
        Extras.setFeedDays(currentAccount, feed, number);
        newer = 0;
        reload();
        update();
    }

    private void askWords(boolean start) {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        field.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(getThemedColor(Theme.key_dialogTextGray3));
        field.setCursorColor(getThemedColor(Theme.key_dialogTextBlack));
        field.setHint(t(start ? "feed.startsHint" : "feed.stopsHint"));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_STOPS)});
        field.setMaxLines(5);
        field.setBackground(Theme.createEditTextDrawable(context, true));
        field.setText(start ? Extras.feedStarts(currentAccount, feed) : Extras.feedStops(currentAccount, feed));
        field.setSelection(field.length());
        final FrameLayout frame = new FrameLayout(context);
        frame.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 0, 24, 0));
        showDialog(new AlertDialog.Builder(context, getResourceProvider()).setTitle(t(start ? "feed.starts" : "feed.stops")).setMessage(t(start ? "feed.startsAsk" : "feed.stopsAsk")).setView(frame)
                .setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
                    AndroidUtilities.hideKeyboard(field);
                    final String typed = field.getText().toString().trim();
                    if (start) {
                        Extras.setFeedStarts(currentAccount, feed, typed);
                        starts = stops(typed);
                        leaveEmptySection();
                        updateTabs();
                    } else {
                        Extras.setFeedStops(currentAccount, feed, typed);
                        stops = stops(typed);
                    }
                    filter();
                    update();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(field)).create());
    }

    private boolean canCopy(Post post) {
        return !TextUtils.isEmpty(post.text) && (post.item != null || !post.message.messageOwner.noforwards
                && !getMessagesController().isPeerNoForwards(post.message.getDialogId()));
    }

    private void select(Post post) {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final String all = post.text.toString();
        final TextView text = new TextView(context);
        text.setText(all);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, Math.max(16, org.telegram.messenger.SharedConfig.fontSize));
        text.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        text.setHighlightColor(getThemedColor(Theme.key_chat_inTextSelectionHighlight));
        text.setPadding(dp(24), dp(4), dp(24), dp(12));
        text.setTextIsSelectable(true);
        if (Build.VERSION.SDK_INT >= 26) {
            text.setTextClassifier(android.view.textclassifier.TextClassifier.NO_OP);
        }
        text.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                for (int i = menu.size() - 1; i >= 0; i--) {
                    final int id = menu.getItem(i).getItemId();
                    if (id != android.R.id.copy && id != android.R.id.selectAll) {
                        menu.removeItem(id);
                    }
                }
                return true;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return false;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
            }
        });
        showDialog(new AlertDialog.Builder(context, getResourceProvider()).setTitle(t("feed.select")).setView(text)
                .setPositiveButton(t("feed.copyAll"), (d, w) -> {
                    if (AndroidUtilities.addToClipboard(all)) {
                        BulletinFactory.of(this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Close), null).create());
    }

    private boolean canSave(Post post) {
        return post.item != null || post.message.canForwardMessage() && !post.message.messageOwner.noforwards
                && !getMessagesController().isPeerNoForwards(post.message.getDialogId());
    }

    private void save(Post post) {
        final long self = getUserConfig().getClientUserId();
        final boolean locked = Groups.isLocked(currentAccount, self);
        if (post.item != null && !locked) {
            showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider()).setTitle(t("feed.save")).setMessage(t("feed.saveOpen"))
                    .setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> saveItem(post.item, self))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null).create());
            return;
        }
        if (post.item != null) {
            saveItem(post.item, self);
            return;
        }
        final ArrayList<MessageObject> parts = new ArrayList<>(post.parts);
        parts.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        if (locked ? Reposts.send(currentAccount, parts, self, false, false, true, null, 0)
                : getSendMessagesHelper().sendMessage(parts, self, false, false, true, 0, 0) == 0) {
            saved();
        }
    }

    private void redraw(Post post) {
        for (int i = 0; listView != null && i < listView.getChildCount(); i++) {
            final View view = listView.getChildAt(i);
            if (view instanceof Cell && ((Cell) view).post == post) {
                ((Cell) view).set(post);
            }
        }
    }

    static String toSave(Rss.Item item) {
        final String text = item.title.isEmpty() ? item.text : item.title;
        final String safe = text.replaceFirst("^[^A-Za-z0-9]+", "").startsWith(GroupCrypto.PREFIX) ? "— " + text : text;
        final String start = text.length() <= SHORT_TEXT ? safe : safe.substring(0, Character.isHighSurrogate(safe.charAt(SHORT_TEXT - 1)) ? SHORT_TEXT - 1 : SHORT_TEXT) + "…";
        return item.link == null ? start : (start + "\n\n" + item.link).trim();
    }

    private void saveItem(Rss.Item item, long self) {
        getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of(toSave(item), self));
        saved();
    }

    private void saved() {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.saved_messages, t("feed.saved")).show();
    }

    private void hide(long dialogId) {
        if (listView == null) {
            return;
        }
        final Post next = visiblePost(dialogId);
        final boolean site = dialogId > 0;
        if (site) {
            Feeds.setSite(currentAccount, feed, dialogId, false);
            sites = Feeds.sites(currentAccount, feed);
            removed.add(dialogId);
        } else if (feed != Feeds.GENERAL) {
            Feeds.setChannel(currentAccount, feed, dialogId, false);
            marks = Feeds.marks(currentAccount, feed);
            removed.add(dialogId);
        } else if (Bookmarks.isSecret(currentAccount, dialogId)) {
            Bookmarks.setInFeed(currentAccount, dialogId, false);
            marks = Bookmarks.inFeed(currentAccount);
            removed.add(dialogId);
        } else {
            hidden.add(String.valueOf(dialogId));
            Extras.setFeedHidden(currentAccount, hidden);
        }
        chosen = Feeds.chosen(currentAccount, feed);
        everything.removeIf(post -> post.dialogId() == dialogId);
        filter();
        leaveEmptySection();
        updateTabs();
        update();
        final int position = next == null ? 0 : positionOf(next);
        listView.layoutManager.scrollToPositionWithOffset(Math.max(0, position), 0);
        BulletinFactory.of(this).createSimpleBulletin(R.raw.done, t(site ? "rss.removedToast" : "feed.removedToast")).show();
    }

    public static class Channels extends UniversalFragment {

        private static final int ALL = 1, FIRST = 100, FIRST_MARK = 1_000_000;
        private final ArrayList<TLRPC.Dialog> channels = new ArrayList<>();
        private final ArrayList<Long> marks = new ArrayList<>();
        private final int feed;
        private HashSet<String> hidden;

        Channels(int feed) {
            this.feed = feed;
        }

        @Override
        public boolean onFragmentCreate() {
            if (Duress.isActive()) {
                return false;
            }
            hidden = Extras.feedHidden(currentAccount);
            marks.addAll(Bookmarks.all(currentAccount).keySet());
            marks.removeIf(id -> Hidden.hides(currentAccount, id));
            addKnown();
            if (feed != Feeds.GENERAL) {
                final HashSet<String> chosen = Feeds.chosen(currentAccount, feed);
                channels.sort((a, b) -> Boolean.compare(chosen.contains(String.valueOf(b.id)), chosen.contains(String.valueOf(a.id))));
            }
            loadAll(MAX_TRIES);
            return super.onFragmentCreate();
        }

        private boolean addKnown() {
            final HashSet<Long> known = new HashSet<>();
            for (TLRPC.Dialog dialog : channels) {
                known.add(dialog.id);
            }
            boolean added = false;
            for (TLRPC.Dialog dialog : channels(getMessagesController())) {
                if (known.add(dialog.id)) {
                    channels.add(dialog);
                    marks.remove((Long) dialog.id);
                    added = true;
                }
            }
            return added;
        }

        private void loadAll(int tries) {
            if (tries == 0 || !(loadMore(getMessagesController(), 0, 0) | loadMore(getMessagesController(), 1, 0))) {
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || Duress.covered()) {
                    return;
                }
                if (addKnown() && listView != null) {
                    listView.adapter.update(true);
                }
                loadAll(tries - 1);
            }, 400);
        }

        @Override
        public View createView(Context context) {
            View view = super.createView(context);
            listView.setSections();
            return view;
        }

        @Override
        protected CharSequence getTitle() {
            return feed == Feeds.GENERAL ? t("feed.channels") : t("feed.channels") + ": " + Feeds.name(currentAccount, feed);
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            final HashSet<String> chosen = Feeds.chosen(currentAccount, feed);
            if (feed == Feeds.GENERAL && !hidden.isEmpty()) {
                items.add(UItem.asButton(ALL, t("feed.showAll")).accent());
            }
            items.add(UItem.asShadow(t(feed == Feeds.GENERAL ? "feed.channelsNote" : "feed.pick")));
            for (int i = 0; i < marks.size(); i++) {
                final Bookmarks.Mark mark = Bookmarks.all(currentAccount).get(marks.get(i));
                if (mark == null) {
                    continue;
                }
                if (i == 0) {
                    items.add(UItem.asHeader(t("mark.title")));
                }
                items.add(UItem.asCheck(FIRST_MARK + i, Bookmarks.title(currentAccount, mark)).setChecked(feed == Feeds.GENERAL ? mark.inFeed : chosen.contains(String.valueOf(marks.get(i)))));
            }
            if (!marks.isEmpty()) {
                items.add(UItem.asShadow(null));
            }
            for (int i = 0; i < channels.size(); i++) {
                final TLRPC.Chat chat = getMessagesController().getChat(-channels.get(i).id);
                final String id = String.valueOf(channels.get(i).id);
                items.add(UItem.asCheck(FIRST + i, chat == null ? "" : chat.title).setChecked(feed == Feeds.GENERAL ? !hidden.contains(id) : chosen.contains(id)));
            }
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.id == ALL) {
                hidden.clear();
            } else if (item.id >= FIRST_MARK) {
                Feeds.setMark(currentAccount, feed, marks.get(item.id - FIRST_MARK), !item.checked);
                listView.adapter.update(true);
                return;
            } else if (feed != Feeds.GENERAL && item.id >= FIRST && item.id - FIRST < channels.size()) {
                Feeds.setChannel(currentAccount, feed, channels.get(item.id - FIRST).id, !item.checked);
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
        private final TextView title, time, text, label, badge, more, show, back, forward;
        private Post post;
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
            badge = textView(15);
            badge.setTypeface(AndroidUtilities.bold());
            badge.setTextColor(0xFFFFFFFF);
            badge.setPadding(dp(10), dp(5), dp(10), dp(5));
            badge.setBackground(Theme.createRoundRectDrawable(dp(14), 0xA0000000));
            frame.addView(badge, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 8, 0, 8, 8));
            back = arrow("‹", Gravity.LEFT);
            forward = arrow("›", Gravity.RIGHT);
            addView(frame, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 0, 10, 0, 0));
            label = textView(14);
            addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            show = textView(16);
            show.setTypeface(AndroidUtilities.bold());
            show.setPadding(0, dp(10), 0, dp(6));
            addView(show, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            text = textView(Math.max(16, org.telegram.messenger.SharedConfig.fontSize));
            addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            more = textView(16);
            more.setTypeface(AndroidUtilities.bold());
            more.setText(t("feed.more"));
            more.setPadding(0, dp(10), 0, dp(6));
            addView(more, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        private TextView arrow(String sign, int side) {
            final TextView view = textView(30);
            view.setText(sign);
            view.setTextColor(0xFFFFFFFF);
            view.setGravity(Gravity.CENTER);
            view.setIncludeFontPadding(false);
            view.setPadding(0, 0, 0, dp(4));
            view.setBackground(Theme.createRoundRectDrawable(dp(22), 0xA0000000));
            frame.addView(view, LayoutHelper.createFrame(44, 44, Gravity.CENTER_VERTICAL | side, 8, 0, 8, 0));
            return view;
        }

        private TextView textView(int size) {
            final TextView view = new TextView(getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            view.setEllipsize(TextUtils.TruncateAt.END);
            return view;
        }

        void set(Post post) {
            this.post = post;
            if (post.item != null) {
                avatarDrawable.setInfo(post.dialogId(), post.item.site.title, null);
                avatar.setImageDrawable(avatarDrawable);
                title.setText(post.item.site.title);
                label.setVisibility(GONE);
                picture.setImageDrawable(null);
                setItem(post);
            } else {
                show.setVisibility(GONE);
                back.setVisibility(GONE);
                forward.setVisibility(GONE);
                frame.setBackground(null);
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

        private void setItem(Post post) {
            final ArrayList<String> list = post.item.pictures;
            final FeedActivity feed = post.feed;
            if (feed != null && feed.always && post.picture == -1 && !post.item.adult && !list.isEmpty()) {
                post.picture = 0;
            }
            final int number = post.picture;
            final boolean chosen = feed != null && number >= 0 && number < list.size(), many = list.size() > 1;
            final android.graphics.Bitmap ready = chosen ? feed.pictures.ready(list.get(number)) : null;
            frame.setVisibility(ready != null || chosen && (many || post.ratio > 0) ? VISIBLE : GONE);
            frame.setBackground(ready != null ? null : Theme.createRoundRectDrawable(dp(10), Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider)));
            badge.setVisibility(many ? VISIBLE : GONE);
            badge.setText((number + 1) + " / " + list.size());
            back.setVisibility(many ? VISIBLE : GONE);
            forward.setVisibility(many ? VISIBLE : GONE);
            if (ready != null) {
                post.ratio = ready.getHeight() / (float) ready.getWidth();
                picture.setImageBitmap(ready);
            }
            show.setVisibility(list.isEmpty() || ready != null ? GONE : VISIBLE);
            show.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider));
            show.setText(!chosen ? t(post.item.adult ? "pic.adult" : "pic.show", list.size()) : t(post.failed ? "pic.again" : "feed.loading"));
            setHeight(post.ratio > 0 ? post.ratio : 0.6f);
            if (chosen && ready == null && !post.failed && post.loading.add(number)) {
                feed.pictures.load(list.get(number), width(), post.tapped, () -> post.picture == number, bitmap -> {
                    post.loading.remove(number);
                    if (post.picture == number) {
                        post.failed = bitmap == null;
                        post.ratio = bitmap == null && !many ? 0 : post.ratio;
                        feed.redraw(post);
                    }
                });
            }
        }

        private static int width() {
            return Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - dp(56);
        }

        private int setHeight(float ratio) {
            final int height = (int) (width() * Math.max(0.4f, Math.min(1.2f, ratio)));
            frame.getLayoutParams().height = height;
            frame.requestLayout();
            return height;
        }

        int arrowAt(float x) {
            final int edge = dp(76);
            return x < edge ? -1 : x > getWidth() - edge ? 1 : 0;
        }

        boolean isShow(float y) {
            return show.getVisibility() == VISIBLE && y >= show.getTop() && y <= show.getBottom();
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
                what = shown ? null : kind;
            } else if ((media || TextUtils.isEmpty(post.text)) && !shown && message.messageText != null) {
                what = TextUtils.isEmpty(post.text) ? message.messageText.toString() : t("feed.attachment");
            }
            label.setVisibility(what == null ? GONE : VISIBLE);
            label.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider));
            label.setText(what);
        }

        boolean isPicture(float y) {
            return frame.getVisibility() == VISIBLE && y >= frame.getTop() && y <= (label.getVisibility() == VISIBLE ? Math.max(frame.getBottom(), label.getBottom()) : frame.getBottom());
        }

        boolean isMore(float y) {
            return more.getVisibility() == VISIBLE && y >= more.getTop() && y <= more.getBottom() + dp(14);
        }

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
            final int width = width(), height = setHeight(big.h / (float) big.w);
            final ColorDrawable empty = new ColorDrawable(Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider));
            if (hidden) {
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
