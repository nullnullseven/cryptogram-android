package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.LaunchActivity;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

public final class Hidden {

    static final class Shelf {
        byte[] key, spare;
        boolean quiet;
        final Map<Long, Set<Long>> chats = new HashMap<>();

        boolean isEmpty() {
            for (Set<Long> ids : chats.values()) {
                if (!ids.isEmpty()) {
                    return false;
                }
            }
            return true;
        }

        boolean has(long user, long id) {
            final Set<Long> ids = chats.get(user);
            return ids != null && ids.contains(id);
        }
    }

    private static final String SHELVES = "hidden_chats", SALT = "hidden_salt", TRIES = "hidden_tries", LAST = "hidden_last", PAGE = "page";
    private static final char PLAIN = '0', SEALED = '1';
    private static final int SIZE = 65536;
    private static final String CHANNEL = "cryptogram_messages";
    private static final int ID = 7402, FREE = 5, MIN = 6, MIN_SPARE = 12, MAX = 200;
    static final int CREATE = 0, CHANGE = 1, SPARE = 2;
    private static final long[] WAITS = {30_000L, 60_000L, 300_000L, 900_000L};
    private static final long FORGET = 3600_000L, HOLD = 1000L;

    private static final Object lock = new Object();
    private static List<Shelf> shelves = new ArrayList<>();
    private static volatile Map<Long, Set<Long>> all = Collections.emptyMap();
    private static volatile Set<Long> quiet = Collections.emptySet(), opened = Collections.emptySet();
    private static volatile List<Shelf> open = Collections.emptyList();
    private static volatile boolean rescued;
    private static boolean working, loaded;
    private static byte[] salt;
    private static int tries;
    private static long last;

    static {
        load();
    }

    private Hidden() {}

    private static SharedPreferences prefs(String name) {
        return ApplicationLoader.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    private static SharedPreferences prefs() {
        return prefs("cryptogram_page");
    }

    static List<Shelf> read(String text) {
        final List<Shelf> list = new ArrayList<>();
        if (text == null) {
            return list;
        }
        try {
            final JSONArray array = new JSONArray(text);
            for (int i = 0; i < array.length(); i++) {
                final JSONObject object = array.getJSONObject(i), chats = object.getJSONObject("chats");
                final Shelf shelf = new Shelf();
                shelf.key = Base64.decode(object.getString("key"), Base64.NO_WRAP);
                shelf.spare = object.has("spare") ? Base64.decode(object.getString("spare"), Base64.NO_WRAP) : null;
                shelf.quiet = object.optBoolean("quiet");
                for (Iterator<String> it = chats.keys(); it.hasNext(); ) {
                    final String user = it.next();
                    final JSONArray ids = chats.getJSONArray(user);
                    final Set<Long> set = new HashSet<>();
                    for (int j = 0; j < ids.length(); j++) {
                        set.add(Long.parseLong(ids.getString(j)));
                    }
                    shelf.chats.put(Long.parseLong(user), set);
                }
                list.add(shelf);
            }
        } catch (Exception e) {
            FileLog.e("hidden chats: " + e.getClass().getSimpleName());
        }
        return list;
    }

    static String write(List<Shelf> list) {
        final JSONArray array = new JSONArray();
        try {
            for (Shelf shelf : list) {
                final JSONObject chats = new JSONObject();
                for (Map.Entry<Long, Set<Long>> e : shelf.chats.entrySet()) {
                    final JSONArray ids = new JSONArray();
                    for (long id : e.getValue()) {
                        ids.put(Long.toString(id));
                    }
                    chats.put(Long.toString(e.getKey()), ids);
                }
                final JSONObject object = new JSONObject().put("key", Base64.encodeToString(shelf.key, Base64.NO_WRAP)).put("quiet", shelf.quiet).put("chats", chats);
                if (shelf.spare != null) {
                    object.put("spare", Base64.encodeToString(shelf.spare, Base64.NO_WRAP));
                }
                array.put(object);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return array.toString();
    }

    private static void count() {
        final Map<Long, Set<Long>> chats = new HashMap<>();
        final Set<Long> silent = new HashSet<>();
        for (Shelf shelf : shelves) {
            for (Map.Entry<Long, Set<Long>> e : shelf.chats.entrySet()) {
                if (e.getValue().isEmpty()) {
                    continue;
                }
                chats.computeIfAbsent(e.getKey(), user -> new HashSet<>()).addAll(e.getValue());
                if (shelf.quiet) {
                    silent.addAll(e.getValue());
                }
            }
        }
        all = chats;
        quiet = silent;
        final Set<Long> ids = new HashSet<>();
        for (Shelf shelf : open) {
            for (Set<Long> set : shelf.chats.values()) {
                ids.addAll(set);
            }
        }
        opened = ids;
    }

    static void load() {
        synchronized (lock) {
            if (loaded || Box.isClosed()) {
                return;
            }
            final SharedPreferences old = prefs("cryptogram");
            final boolean seals = Vault.sealsSession(), moves = old.contains(SHELVES) || old.contains(SALT) || old.contains(TRIES) || old.contains(LAST);
            final String saved = prefs().getString(PAGE, null);
            final boolean read = saved != null && restore(saved);
            if (!read && moves) {
                shelves = read(old.getString(SHELVES, null));
                salt = old.contains(SALT) ? Base64.decode(old.getString(SALT, null), Base64.NO_WRAP) : null;
                tries = old.getInt(TRIES, 0);
                last = old.getLong(LAST, 0);
            }
            if (salt == null) {
                salt = fresh();
            }
            loaded = true;
            boolean kept = read;
            if (saved == null || moves && !read || read && saved.charAt(0) != (seals ? SEALED : PLAIN)) {
                kept = store();
            }
            if (moves && kept) {
                old.edit().remove(SHELVES).remove(SALT).remove(TRIES).remove(LAST).commit();
            }
            count();
        }
    }

    private static byte[] fresh() {
        final byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return salt;
    }

    private static boolean restore(String saved) {
        try {
            final byte[] value = Base64.decode(saved.substring(1), Base64.NO_WRAP);
            final ByteBuffer page = ByteBuffer.wrap(saved.charAt(0) == SEALED ? Vault.unseal(PAGE, value) : value);
            final byte[] text = new byte[page.getInt()];
            page.get(text);
            final JSONObject object = new JSONObject(new String(text, StandardCharsets.UTF_8));
            final byte[] was = Base64.decode(object.getString("salt"), Base64.NO_WRAP);
            tries = object.getInt("tries");
            last = object.getLong("last");
            shelves = read(object.getString("chats"));
            salt = was;
            return true;
        } catch (Exception e) {
            FileLog.e("hidden chats: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean store() {
        if (!loaded) {
            return false;
        }
        try {
            final byte[] text = new JSONObject().put("salt", Base64.encodeToString(salt, Base64.NO_WRAP)).put("tries", tries).put("last", last)
                    .put("chats", write(shelves)).toString().getBytes(StandardCharsets.UTF_8);
            final byte[] page = ByteBuffer.allocate((text.length + 4 + SIZE - 1) / SIZE * SIZE).putInt(text.length).put(text).array();
            final boolean seals = Vault.sealsSession();
            return prefs().edit().putString(PAGE, (seals ? SEALED : PLAIN) + Base64.encodeToString(seals ? Vault.seal(PAGE, page) : page, Base64.NO_WRAP)).commit();
        } catch (Exception e) {
            FileLog.e("hidden chats: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static void renew() {
        synchronized (lock) {
            store();
        }
    }

    private static boolean save() {
        shelves.removeIf(shelf -> shelf.isEmpty() && !open.contains(shelf));
        final boolean stored = store();
        count();
        return stored;
    }

    static void clear() {
        synchronized (lock) {
            open = Collections.emptyList();
            rescued = false;
            shelves = new ArrayList<>();
            salt = fresh();
            tries = 0;
            last = 0;
            if (!loaded || !store()) {
                prefs().edit().clear().commit();
            }
            count();
        }
    }

    private static long user(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    private static long owner(int account, long dialogId) {
        if (!DialogObject.isEncryptedDialog(dialogId)) {
            return dialogId;
        }
        final TLRPC.EncryptedChat chat = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
        return chat == null ? 0 : chat.user_id;
    }

    static boolean any(int account) {
        return !all.isEmpty() && all.containsKey(user(account));
    }

    public static boolean hides(int account, long dialogId) {
        if (dialogId == 0 || all.isEmpty()) {
            return false;
        }
        final Set<Long> ids = all.get(user(account));
        return ids != null && ids.contains(owner(account, dialogId));
    }

    static boolean allows(int account, long dialogId) {
        return !hides(account, dialogId) || !open.isEmpty() && !Duress.isActive() && opened.contains(owner(account, dialogId));
    }

    static ArrayList<Long> ids(int account) {
        final Set<Long> ids = all.get(user(account));
        return ids == null ? new ArrayList<>() : new ArrayList<>(ids);
    }

    static void onMigrated(int account, long from, long to) {
        if (!hides(account, from) || hides(account, to)) {
            return;
        }
        synchronized (lock) {
            for (Shelf shelf : shelves) {
                if (shelf.has(user(account), from)) {
                    shelf.chats.get(user(account)).add(to);
                }
            }
            save();
        }
    }

    public static boolean isOpen() {
        return !open.isEmpty();
    }

    static ArrayList<Long> shown(int account) {
        final Set<Long> ids = new HashSet<>();
        synchronized (lock) {
            for (Shelf shelf : open) {
                ids.addAll(shelf.chats.getOrDefault(user(account), Collections.emptySet()));
            }
        }
        return new ArrayList<>(ids);
    }

    static boolean isRescued() {
        return rescued;
    }

    private static Shelf only() {
        final List<Shelf> list = open;
        return rescued || list.size() != 1 ? null : list.get(0);
    }

    static boolean tells() {
        final Shelf shelf = only();
        return shelf != null && !shelf.quiet;
    }

    static void setTells(boolean value) {
        synchronized (lock) {
            final Shelf shelf = only();
            if (shelf != null) {
                shelf.quiet = !value;
                save();
            }
        }
    }

    static long left(int tries, long passed) {
        return tries < FREE || passed > FORGET ? 0 : Math.max(0, WAITS[Math.min(tries - FREE, WAITS.length - 1)] - passed);
    }

    static long passed(long last, long now) {
        return now >= last ? now - last : now;
    }

    private static long left() {
        synchronized (lock) {
            return left(tries, passed(last, SystemClock.elapsedRealtime()));
        }
    }

    private static Runnable spend() {
        synchronized (lock) {
            final long before = last, now = SystemClock.elapsedRealtime();
            final int count = passed(before, now) > FORGET ? 0 : tries;
            tries = count + 1;
            last = now;
            store();
            return () -> {
                synchronized (lock) {
                    tries = count;
                    last = before;
                    store();
                }
            };
        }
    }

    private static byte[] salt() {
        synchronized (lock) {
            return salt;
        }
    }

    static Shelf find(List<Shelf> list, byte[] key) {
        Shelf found = null;
        for (Shelf shelf : list) {
            if (MessageDigest.isEqual(shelf.key, key)) {
                found = shelf;
            }
        }
        return found;
    }

    static List<Shelf> rescue(List<Shelf> list, byte[] key) {
        final List<Shelf> found = new ArrayList<>();
        for (Shelf shelf : list) {
            if (shelf.spare != null && MessageDigest.isEqual(shelf.spare, key)) {
                found.add(shelf);
            }
        }
        return found;
    }

    static boolean taken(List<Shelf> list, byte[] key, int purpose) {
        return purpose != CREATE && find(list, key) != null || purpose != SPARE && !rescue(list, key).isEmpty();
    }

    static String weakness(String typed, int min) {
        final String password = Backup.cleanPassword(typed);
        final int length = password.codePointCount(0, password.length());
        return length < min ? "hide.short" : length > MAX ? "weak.long" : null;
    }

    private static boolean usable(BaseFragment screen) {
        return screen != null && screen.getParentActivity() != null && !Duress.covered() && !ApplicationLoader.mainInterfacePaused;
    }

    private static boolean waits(BaseFragment screen) {
        final long left = left();
        if (left > 0) {
            message(screen, t("hide.wait", LocaleController.formatPluralString("Seconds", (int) (left / 1000) + 1)));
        }
        return left > 0;
    }

    static void message(BaseFragment screen, String text) {
        if (usable(screen)) {
            screen.showDialog(new AlertDialog.Builder(screen.getParentActivity()).setTitle(t("hide.title")).setMessage(text)
                    .setPositiveButton(LocaleController.getString(R.string.OK), null).create());
        }
    }

    interface Checked {
        void run(byte[] key, boolean known);
    }

    private static void check(BaseFragment screen, String typed, boolean guess, Checked done) {
        if (working || !usable(screen) || waits(screen)) {
            return;
        }
        working = true;
        final AlertDialog progress = new AlertDialog(screen.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        progress.show();
        final Runnable forgive = spend();
        Utilities.globalQueue.postRunnable(() -> {
            byte[] key = null;
            try {
                key = Backup.stretch(typed, salt());
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final byte[] made = key;
            AndroidUtilities.runOnUIThread(() -> {
                working = false;
                try {
                    progress.dismiss();
                } catch (Exception e) {
                    FileLog.e(e);
                }
                final boolean known;
                synchronized (lock) {
                    known = made != null && (find(shelves, made) != null || !rescue(shelves, made).isEmpty());
                }
                if (known && guess || made == null) {
                    forgive.run();
                }
                if (!usable(screen)) {
                    return;
                }
                if (made == null) {
                    message(screen, t("box.noMemory"));
                    return;
                }
                done.run(made, known);
            });
        });
    }

    private static void password(BaseFragment screen, boolean makes, boolean spare, Utilities.Callback<String> done) {
        final Context context = screen.getParentActivity();
        final LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.VERTICAL);
        final EditTextBoldCursor first = VaultActivity.field(page, t("box.password")), second = makes ? VaultActivity.field(page, t("box.repeat")) : null;
        final AlertDialog dialog = new AlertDialog.Builder(context).setTitle(t(spare ? "hide.spare" : "hide.title")).setMessage(t(spare ? "hide.spareMake" : makes ? "hide.make" : "hide.enter")).setView(page)
                .setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> {
                    AndroidUtilities.hideKeyboard(first);
                    final String typed = first.getText().toString(), again = makes ? second.getText().toString() : typed;
                    first.setText("");
                    d.dismiss();
                    final int min = spare ? MIN_SPARE : MIN;
                    final String weak = makes ? weakness(typed, min) : null;
                    if (weak != null) {
                        message(screen, t(weak, min));
                    } else if (!Backup.cleanPassword(typed).equals(Backup.cleanPassword(again))) {
                        message(screen, t("box.differ"));
                    } else if (!Backup.cleanPassword(typed).isEmpty()) {
                        done.run(typed);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(first)).create();
        (makes ? second : first).setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                return true;
            }
            return false;
        });
        if (makes) {
            first.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        }
        screen.showDialog(dialog);
        first.requestFocus();
        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showKeyboard(first), 300);
    }

    public static boolean ask(BaseFragment screen) {
        if (Duress.isActive() || !usable(screen)) {
            return false;
        }
        if (!waits(screen)) {
            password(screen, false, false, typed -> check(screen, typed, true, (key, known) -> {
                if (!known) {
                    message(screen, t("hide.none"));
                    return;
                }
                synchronized (lock) {
                    final Shelf shelf = find(shelves, key);
                    rescued = shelf == null;
                    open = rescued ? rescue(shelves, key) : Collections.singletonList(shelf);
                    count();
                }
                secure();
                NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(ID);
                screen.presentFragment(new HiddenChats());
            }));
        }
        return true;
    }

    static void make(BaseFragment screen, int purpose, Utilities.Callback<byte[]> done) {
        if (usable(screen) && !waits(screen)) {
            password(screen, true, purpose == SPARE, typed -> check(screen, typed, false, (key, known) -> {
                if (SharedConfig.checkPasscode(typed)) {
                    message(screen, t("hide.same"));
                    return;
                }
                final boolean taken;
                synchronized (lock) {
                    taken = taken(shelves, key, purpose);
                }
                if (taken) {
                    message(screen, t("hide.taken"));
                } else {
                    done.run(key);
                }
            }));
        }
    }

    static void offer(BaseFragment screen, byte[] key) {
        if (usable(screen)) {
            screen.showDialog(new AlertDialog.Builder(screen.getParentActivity()).setTitle(t("hide.title")).setMessage(t("hide.done") + "\n\n" + t("hide.spareAsk"))
                    .setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> {
                        d.dismiss();
                        makeSpare(screen, key);
                    })
                    .setNegativeButton(LocaleController.getString(R.string.ContactsPermissionAlertNotNow), null).create());
        }
    }

    static void makeSpare(BaseFragment screen, byte[] key) {
        make(screen, SPARE, spare -> {
            final boolean saved = setSpare(key, spare);
            if (saved) {
                message(screen, t("hide.spareSet"));
            }
        });
    }

    static void makeSpare(BaseFragment screen) {
        final Shelf shelf = only();
        if (shelf != null) {
            makeSpare(screen, shelf.key);
        }
    }

    static boolean setSpare(byte[] key, byte[] spare) {
        synchronized (lock) {
            final Shelf shelf = find(shelves, key);
            if (shelf == null) {
                return false;
            }
            shelf.spare = spare;
            return save();
        }
    }

    public static boolean hold(View bar, BaseFragment screen, Utilities.Callback0Return<Boolean> fits) {
        AndroidUtilities.runOnUIThread(() -> {
            if (bar.isPressed() && fits.run() && ask(screen)) {
                bar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
        }, HOLD);
        return false;
    }

    static void put(int account, byte[] key, Collection<Long> dialogIds) {
        final Set<Long> ids = new HashSet<>(dialogIds);
        ids.remove(user(account));
        ids.remove(0L);
        if (user(account) == 0 || ids.isEmpty()) {
            return;
        }
        synchronized (lock) {
            Shelf shelf = find(shelves, key);
            if (shelf == null) {
                shelf = new Shelf();
                shelf.key = key;
                shelves.add(shelf);
            }
            shelf.chats.computeIfAbsent(user(account), user -> new HashSet<>()).addAll(ids);
            save();
        }
        changed(account);
    }

    static void add(int account, Collection<Long> dialogIds) {
        final Shelf shelf = only();
        if (shelf != null) {
            put(account, shelf.key, dialogIds);
        }
    }

    static void show(int account, long dialogId) {
        boolean found = false;
        synchronized (lock) {
            for (Shelf shelf : open) {
                final Set<Long> ids = shelf.chats.get(user(account));
                found |= ids != null && ids.remove(dialogId);
            }
            if (found) {
                save();
            }
        }
        if (found) {
            changed(account);
        }
    }

    static void showAll() {
        synchronized (lock) {
            if (open.isEmpty()) {
                return;
            }
            shelves.removeAll(open);
            open = Collections.emptyList();
            rescued = false;
            save();
        }
        secure();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                changed(a);
            }
        }
    }

    static boolean change(byte[] key) {
        synchronized (lock) {
            final Shelf shelf = only();
            if (shelf == null || taken(shelves, key, CHANGE)) {
                return false;
            }
            shelf.key = key;
            return save();
        }
    }

    private static void changed(int account) {
        Duress.refreshHidden(account);
        final LaunchActivity activity = LaunchActivity.instance;
        if (!isOpen() && activity != null && activity.cryptogramShowsHidden()) {
            Duress.setScreensStale();
            activity.cryptogramCloseStale();
        }
    }

    private static void secure() {
        final LaunchActivity activity = LaunchActivity.instance;
        if (activity != null) {
            activity.cryptogramSecure();
        }
    }

    public static boolean close() {
        final boolean was;
        synchronized (lock) {
            was = isOpen();
            open = Collections.emptyList();
            rescued = false;
            if (was) {
                if (shelves.removeIf(Shelf::isEmpty)) {
                    save();
                } else {
                    count();
                }
            }
        }
        new Thread(Hidden::renew).start();
        if (was) {
            final MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
            if (playing != null && hides(playing.currentAccount, playing.getDialogId())) {
                MediaController.getInstance().cryptogramStop();
            }
            Duress.setScreensStale();
            AndroidUtilities.runOnUIThread(Hidden::secure);
        }
        return was;
    }

    static void leave() {
        if (close()) {
            final LaunchActivity activity = LaunchActivity.instance;
            if (activity == null || !activity.cryptogramShowsHidden()) {
                Duress.takeScreensStale();
            } else {
                AndroidUtilities.runOnUIThread(activity::cryptogramCloseStale);
            }
        }
    }

    public static void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            final NotificationChannel channel = new NotificationChannel(CHANNEL, t("hide.channel"), NotificationManager.IMPORTANCE_HIGH);
            channel.setLockscreenVisibility(NotificationCompat.VISIBILITY_PRIVATE);
            ApplicationLoader.applicationContext.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    public static void onNew(int account, Collection<MessageObject> messages) {
        if (messages == null || Duress.isActive() || !any(account)) {
            return;
        }
        final ArrayList<MessageObject> mine = new ArrayList<>();
        for (MessageObject message : messages) {
            if (message != null && message.messageOwner != null && !message.isOut() && !message.isStoryPush && !message.isReactionPush && !message.isStoryReactionPush
                    && (message.messageOwner.action == null || message.messageOwner.action instanceof TLRPC.TL_messageActionEmpty || message.messageOwner.action instanceof TLRPC.TL_messageActionPhoneCall)
                    && hides(account, message.getDialogId())) {
                mine.add(message);
            }
        }
        Groups.removeService(mine);
        Blocked.remove(mine);
        KeepAlive.removeMine(account, mine);
        boolean loud = false, any = false;
        for (MessageObject message : mine) {
            final long dialogId = message.getDialogId();
            if (quiet.contains(owner(account, dialogId)) || MessagesController.getInstance(account).isDialogMuted(dialogId, 0)
                    || !ApplicationLoader.mainInterfacePaused && allows(account, dialogId)) {
                continue;
            }
            any = true;
            loud |= !message.messageOwner.silent;
        }
        if (any) {
            tell(loud);
        }
    }

    private static void tell(boolean loud) {
        try {
            createChannel();
            final Context context = ApplicationLoader.applicationContext;
            final Intent intent = new Intent(context, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            NotificationManagerCompat.from(context).notify(ID, new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(LocaleController.getString(R.string.AppName))
                    .setContentText(LocaleController.getString(R.string.YouHaveNewMessage))
                    .setContentIntent(PendingIntent.getActivity(context, ID, intent, PendingIntent.FLAG_IMMUTABLE))
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setSilent(!loud)
                    .setAutoCancel(true)
                    .build());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
