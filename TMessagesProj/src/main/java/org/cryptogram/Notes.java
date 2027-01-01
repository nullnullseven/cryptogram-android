package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextDetailCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityTopPanelLayout;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.ProfileActivity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

public class Notes extends UniversalFragment {

    static final int MAX = 300;

    static final class Note {
        final String name, username, text;

        Note(String name, String username, String text) {
            this.name = line(name);
            this.username = line(username);
            this.text = text.trim();
        }

        private static String line(String value) {
            final String line = value == null ? "" : value.replace('\n', ' ').trim();
            return line.length() > 200 ? line.substring(0, 200) : line;
        }

        byte[] encode() {
            return (name + "\n" + username + "\n" + text).getBytes(StandardCharsets.UTF_8);
        }

        static Note decode(byte[] value) {
            final String[] parts = value == null ? new String[0] : new String(value, StandardCharsets.UTF_8).split("\n", 3);
            return parts.length < 3 || parts[2].trim().isEmpty() ? null : new Note(parts[0], parts[1], parts[2]);
        }

        String before(String nowName, String nowUsername) {
            if (line(nowName).equals(name) && (username.isEmpty() || line(nowUsername).equals(username))) {
                return null;
            }
            final String tag = username.isEmpty() ? "" : "@" + username;
            final String both = name.isEmpty() || tag.isEmpty() ? name + tag : name + ", " + tag;
            return both.isEmpty() ? null : both;
        }
    }

    private static final Set<Line> lines = Collections.newSetFromMap(new WeakHashMap<>());

    private final ArrayList<Long> ids = new ArrayList<>();

    public static boolean available(int account, TLRPC.User user) {
        return user != null && !Duress.isActive() && !Duress.refuses(account, user.id) && !UserObject.isUserSelf(user) && !UserObject.isReplyUser(user)
                && !UserObject.isAnonymous(user) && !UserObject.isService(user.id) && user.id != UserObject.VERIFY && user.id != UserObject.OAUTH;
    }

    private static Note read(int account, long userId) {
        final GroupCrypto crypto = Groups.crypto(account);
        if (crypto == null) {
            throw new IllegalStateException("no store");
        }
        return Note.decode(crypto.note(userId));
    }

    private static Note get(int account, long userId) {
        try {
            return read(account, userId);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    private static String name(TLRPC.User user) {
        return user == null || UserObject.isDeleted(user) ? "" : ContactsController.formatName(user.first_name, user.last_name);
    }

    private static String before(Note note, TLRPC.User user) {
        return user == null || user.min ? null : note.before(name(user), UserObject.getPublicUsername(user));
    }

    private static void save(BaseFragment screen, long userId, Note note) {
        final int account = screen.getCurrentAccount();
        boolean done = false;
        try {
            if (!Duress.isActive()) {
                Groups.crypto(account).setNote(userId, note == null ? null : note.encode());
                done = true;
                Backups.touch(account);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        for (Line line : new ArrayList<>(lines)) {
            line.refresh(true);
        }
        if (screen instanceof Notes) {
            ((Notes) screen).update();
        } else if (screen instanceof ProfileActivity) {
            ((ProfileActivity) screen).updateListAnimated(false);
        }
        BulletinFactory.of(screen).createSimpleBulletin(done ? R.raw.done : R.raw.error, t(!done ? "note.failed" : note == null ? "note.removed" : "note.saved")).show();
    }

    public static void edit(BaseFragment screen, long userId) {
        final Context context = screen.getParentActivity();
        if (context == null || Duress.isActive()) {
            return;
        }
        final int account = screen.getCurrentAccount();
        final Note old;
        try {
            old = read(account, userId);
        } catch (Exception e) {
            FileLog.e(e);
            BulletinFactory.of(screen).createSimpleBulletin(R.raw.error, t("note.failed")).show();
            return;
        }
        final TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
        final EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        field.setTextColor(screen.getThemedColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(screen.getThemedColor(Theme.key_dialogTextGray3));
        field.setCursorColor(screen.getThemedColor(Theme.key_dialogTextBlack));
        field.setHint(t("note.hint"));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX)});
        field.setMaxLines(5);
        field.setBackground(Theme.createEditTextDrawable(context, true));
        field.setText(old == null ? "" : old.text);
        field.setSelection(field.length());
        final FrameLayout frame = new FrameLayout(context);
        frame.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 0, 24, 0));
        final String before = old == null ? null : before(old, user);
        final AlertDialog.Builder builder = new AlertDialog.Builder(context, screen.getResourceProvider()).setTitle(t("note.menu"))
                .setMessage((before == null ? "" : t("note.before", before) + "\n\n") + t("note.ask")).setView(frame)
                .setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
                    AndroidUtilities.hideKeyboard(field);
                    final String typed = field.getText().toString().trim();
                    if (!typed.isEmpty()) {
                        save(screen, userId, old == null ? new Note(name(user), UserObject.getPublicUsername(user), typed) : new Note(old.name, old.username, typed));
                    } else if (old != null) {
                        save(screen, userId, null);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(field));
        if (old != null) {
            builder.setNeutralButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                AndroidUtilities.hideKeyboard(field);
                save(screen, userId, null);
            });
        }
        screen.showDialog(builder.create());
        if (old == null) {
            AndroidUtilities.runOnUIThread(() -> {
                if (field.isAttachedToWindow() && !Duress.covered()) {
                    field.requestFocus();
                    AndroidUtilities.showKeyboard(field);
                }
            }, 250);
        }
    }

    public static boolean exists(int account, long userId) {
        return userId > 0 && available(account, MessagesController.getInstance(account).getUser(userId)) && get(account, userId) != null;
    }

    public static void bind(ProfileActivity profile, TextDetailCell cell, long userId) {
        final int account = profile.getCurrentAccount();
        final TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
        final Note note = available(account, user) ? get(account, userId) : null;
        final String before = note == null ? null : before(note, user);
        final SpannableStringBuilder value = new SpannableStringBuilder(t("note.menu"));
        if (before != null) {
            final int start = value.append(" · ").length();
            value.append(t("note.before", before));
            value.setSpan(new ForegroundColorSpan(profile.getThemedColor(Theme.key_text_RedRegular)), start, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        cell.setTextAndValue(note == null ? "" : note.text, value, false);
    }

    public static void attach(ChatActivity chat, ChatActivityTopPanelLayout panel, TLRPC.User user) {
        if (!available(chat.getCurrentAccount(), user)) {
            return;
        }
        final Line line = new Line(chat, panel, user.id);
        panel.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));
        panel.setPriority(line, 0);
        panel.setDebugName(line, "cryptogram: note");
        lines.add(line);
        line.refresh(false);
    }

    private static final class Line extends LinearLayout implements NotificationCenter.NotificationCenterDelegate {

        private final ChatActivity chat;
        private final ChatActivityTopPanelLayout panel;
        private final long userId;
        private final TextView first, second;

        Line(ChatActivity chat, ChatActivityTopPanelLayout panel, long userId) {
            super(chat.getContext());
            this.chat = chat;
            this.panel = panel;
            this.userId = userId;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(14), 0, dp(14), 0);
            first = row(Theme.key_windowBackgroundWhiteBlackText);
            second = row(Theme.key_text_RedRegular);
            setOnClickListener(v -> edit(chat, userId));
        }

        private TextView row(int color) {
            final TextView row = new TextView(getContext());
            row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            row.setTextColor(chat.getThemedColor(color));
            row.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return row;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            NotificationCenter.getInstance(chat.getCurrentAccount()).addObserver(this, NotificationCenter.updateInterfaces);
            NotificationCenter.getInstance(chat.getCurrentAccount()).addObserver(this, NotificationCenter.userInfoDidLoad);
            refresh(false);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            NotificationCenter.getInstance(chat.getCurrentAccount()).removeObserver(this, NotificationCenter.updateInterfaces);
            NotificationCenter.getInstance(chat.getCurrentAccount()).removeObserver(this, NotificationCenter.userInfoDidLoad);
        }

        @Override
        public void didReceivedNotification(int id, int account, Object... args) {
            if (id == NotificationCenter.userInfoDidLoad ? (Long) args[0] == userId : ((Integer) args[0] & MessagesController.UPDATE_MASK_NAME) != 0) {
                refresh(true);
            }
        }

        void refresh(boolean animated) {
            final int account = chat.getCurrentAccount();
            final TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
            final Note note = available(account, user) ? get(account, userId) : null;
            final String before = note == null ? null : before(note, user);
            if (before != null) {
                final String title = t("note.line");
                final SpannableStringBuilder text = new SpannableStringBuilder(title + " " + note.text.replace('\n', ' '));
                text.setSpan(new ForegroundColorSpan(chat.getThemedColor(Theme.key_windowBackgroundWhiteBlueText)), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                first.setText(text);
                second.setText(t("note.before", before));
            } else {
                first.setText("");
                second.setText("");
            }
            panel.setViewVisible(this, before != null, animated);
        }
    }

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
        return t("note.title");
    }

    private static List<Long> all(int account) {
        final List<Long> all = new ArrayList<>();
        final GroupCrypto crypto = Groups.crypto(account);
        if (crypto != null) {
            for (long id : crypto.notes()) {
                if (!Duress.hides(account, id)) {
                    all.add(id);
                }
            }
        }
        return all;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        ids.clear();
        if (Duress.isActive()) {
            return;
        }
        for (long id : all(currentAccount)) {
            final Note note = get(currentAccount, id);
            if (note != null) {
                final String now = name(getMessagesController().getUser(id));
                items.add(UItem.asButton(ids.size() + 1, now.isEmpty() ? note.name.isEmpty() ? "ID " + id : note.name : now, note.text.replace('\n', ' ')));
                ids.add(id);
            }
        }
        items.add(UItem.asShadow((ids.isEmpty() ? t("note.empty", t("note.menu")) + "\n\n" : "") + t("note.about")));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id > 0 && item.id <= ids.size()) {
            edit(this, ids.get(item.id - 1));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
