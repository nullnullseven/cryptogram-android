package org.cryptogram;

import android.app.Activity;
import android.app.Dialog;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatsWidgetProvider;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.ContactsWidgetProvider;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FeedWidgetProvider;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.support.LongSparseIntArray;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import androidx.collection.LongSparseArray;

/**
 * The spare passcode opens the app as if it were the usual Telegram: chosen chats are hidden, and so is every trace of
 * Cryptogram: locks, warnings, settings and all chats where encryption has ever been used. If one account is chosen,
 * the others are hidden too, with their notifications and calls.
 *
 * The mode survives a restart of the app and ends only when the main passcode is entered on the lock screen.
 * This protects against a person looking through the app. It does not protect against forensic analysis:
 * hidden chats stay in the local Telegram database and on Telegram's servers.
 */
public final class Duress {

    private static final String KEY_HASH = "duress_hash";
    private static final String KEY_SALT = "duress_salt";
    private static final String KEY_ACTIVE = "duress_active";
    private static final String KEY_HIDDEN = "duress_hidden_";
    private static final String KEY_ACCOUNT = "duress_account"; // the only account to be shown, by user id; 0: all
    private static final String KEY_OTHERS = "duress_others"; // while the mode is on: accounts that are not shown
    private static final String KEY_BACK = "duress_back"; // the account to return to
    private static final String KEY_SINCE = "duress_since"; // when the mode was turned on

    private static final ConcurrentHashMap<Long, Set<Long>> hidden = new ConcurrentHashMap<>();
    private static volatile boolean active;
    private static volatile Set<Long> others = Collections.emptySet();

    static {
        SharedPreferences p = prefs();
        if (p.contains("duress_mode") || p.contains("duress_hash_clean")) {
            // one version had two spare passcodes; the second one stays, or the first if it was the only one
            SharedPreferences.Editor editor = p.edit();
            String hash = p.getString("duress_hash_clean", null), salt = p.getString("duress_salt_clean", null);
            if (hash != null && salt != null) {
                editor.putString(KEY_HASH, hash).putString(KEY_SALT, salt);
            }
            editor.putBoolean(KEY_ACTIVE, p.getInt("duress_mode", p.getBoolean(KEY_ACTIVE, false) ? 1 : 0) != 0);
            editor.remove("duress_mode").remove("duress_hash_clean").remove("duress_salt_clean").commit();
        }
        active = p.getBoolean(KEY_ACTIVE, false);
        others = readIds(KEY_OTHERS);
    }
    private static volatile boolean screensStale;

    private Duress() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram", Activity.MODE_PRIVATE);
    }

    // ---- passcode ----

    public static boolean isConfigured() {
        return prefs().contains(KEY_HASH);
    }

    /** True while the app is open with the spare passcode and has to look like the usual Telegram. */
    public static boolean isActive() {
        return active;
    }

    public static void setPasscode(String passcode) {
        byte[] salt = new byte[16];
        Utilities.random.nextBytes(salt);
        prefs().edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, hash(passcode, salt))
                .commit();
    }

    /** Turns the spare passcode off. The list of chats is kept. */
    public static void removePasscode() {
        prefs().edit().remove(KEY_HASH).remove(KEY_SALT).commit();
        setActive(false);
    }

    /** Everything is forgotten: used when the last account logs out. */
    public static void clear() {
        prefs().edit().clear().commit();
        Extras.forgetFeed();
        hidden.clear();
        others = Collections.emptySet();
        if (active) {
            active = false;
            refreshColors();
        }
    }

    /** The colours of Cryptogram go with the spare passcode and come back with the main one. */
    private static void refreshColors() {
        if (!Extras.cyberChosen()) {
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            // at once: the screens are built again right after the passcode and must not see the old colours
            org.telegram.ui.ActionBar.Theme.refreshThemeColors();
        } else {
            AndroidUtilities.runOnUIThread(org.telegram.ui.ActionBar.Theme::refreshThemeColors);
        }
    }

    public static boolean matches(String passcode) {
        SharedPreferences p = prefs();
        String expected = p.getString(KEY_HASH, null);
        String salt = p.getString(KEY_SALT, null);
        if (expected == null || salt == null) {
            return false;
        }
        String actual = hash(passcode, Base64.decode(salt, Base64.NO_WRAP));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String passcode, byte[] salt) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(salt);
            digest.update(passcode.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(digest.digest(salt), Base64.NO_WRAP);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Lock screen: the passcode that was entered decides which mode the app opens in. */
    public static boolean unlock(String passcode) {
        if (SharedConfig.checkPasscode(passcode)) {
            setActive(false);
            return true;
        }
        if (matches(passcode)) {
            setActive(true);
            return true;
        }
        return false;
    }

    /** Confirmation inside the open app: never switches the mode. */
    public static boolean confirm(String passcode) {
        return active ? matches(passcode) : SharedConfig.checkPasscode(passcode);
    }

    private static void setActive(boolean value) {
        if (active == value) {
            return;
        }
        if (value) {
            hideOthers();
            prefs().edit().putLong(KEY_SINCE, System.currentTimeMillis()).commit();
        }
        active = value;
        prefs().edit().putBoolean(KEY_ACTIVE, value).commit();
        if (value) {
            ensureAccount();
        } else {
            showOthers();
        }
        screensStale = true;
        refreshColors();
        if (value) {
            // music or a voice message from a hidden chat would keep showing its name
            MediaController.getInstance().cryptogramStop();
            // and so would the panel of a call that is going on
            VoIPService call = VoIPService.getSharedInstance();
            if (call != null && (hidesAccount(call.getAccount()) || hides(call.getAccount(), call.getCallerId()))) {
                call.hangUp();
            }
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                // the settings of the phone list the accounts, its phone book has their contacts
                ContactsController.getInstance(a).checkAppAccount();
                // the last messages in the chat list keep the text they were made with
                Groups.refreshPreviews(a);
                refresh(a);
            }
        }
        refreshWidgets();
        org.telegram.messenger.TelegramMediaSession.cryptogramReset(); // other players and cars get the names of chats with music
    }

    /** Widgets on the home screen may belong to an account that has just been hidden or shown. */
    private static void refreshWidgets() {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(ApplicationLoader.applicationContext);
            for (Class<?> type : new Class<?>[]{ChatsWidgetProvider.class, ContactsWidgetProvider.class, FeedWidgetProvider.class}) {
                int[] ids = manager.getAppWidgetIds(new ComponentName(ApplicationLoader.applicationContext, type));
                if (ids != null && ids.length > 0) {
                    manager.notifyAppWidgetViewDataChanged(ids, R.id.list_view);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void refresh(int account) {
        if (active) {
            NotificationsController.getInstance(account).cryptogramForgetHidden();
        }
        // a non-null argument makes sorting work even while the main screen is paused
        MessagesController.getInstance(account).sortDialogs(new LongSparseArray<>());
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.reloadHints);
        // rebuilds notifications and the unread counter from the database
        MessagesStorage.getInstance(account).loadUnreadMessages();
        MessagesStorage.getInstance(account).updateWidgetsOf(concealed(account));
        // the alphabetical lists of contacts are built without the hidden people
        ContactsController.getInstance(account).loadContacts(true, 0);
    }

    /** An encrypted message has come to a chat that had none before: with the spare passcode the chat has to go. */
    static void onTouched(int account) {
        if (active) {
            AndroidUtilities.runOnUIThread(() -> refresh(account));
        }
    }

    /** True once after the mode has changed: screens opened before that must be closed. */
    public static boolean takeScreensStale() {
        boolean result = screensStale;
        screensStale = false;
        return result;
    }

    /** The app shows the lock screen or pretends to be the usual Telegram: no window of Cryptogram may come up now. */
    static boolean covered() {
        return active || SharedConfig.appLocked;
    }

    private static final Set<Dialog> windows = Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /** Every alert and sheet reports here: many of them belong to no screen and would outlive it. Main thread. */
    public static void opened(Dialog window) {
        windows.add(window);
    }

    /** What was opened in one mode must not be seen in the other. */
    public static void closeWindows() {
        for (Dialog window : new ArrayList<>(windows)) {
            try {
                if (!window.isShowing()) {
                    continue;
                }
                if (window.getWindow() != null) {
                    window.getWindow().getDecorView().setVisibility(View.INVISIBLE); // the closing animation would show it
                }
                if (window instanceof BottomSheet) {
                    ((BottomSheet) window).dismissInternal(); // the usual way may ask whether to close
                } else {
                    window.dismiss();
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        windows.clear();
    }

    // ---- the only account to be shown ----

    /** User id of the account that stays with the spare passcode; 0: all accounts stay. */
    public static long getAccount() {
        return prefs().getLong(KEY_ACCOUNT, 0);
    }

    public static void setAccount(long userId) {
        prefs().edit().putLong(KEY_ACCOUNT, userId).commit();
    }

    /** The slot where the user is logged in, or -1. */
    public static int slotOf(long userId) {
        for (int a = 0; userId != 0 && a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && UserConfig.getInstance(a).getClientUserId() == userId) {
                return a;
            }
        }
        return -1;
    }

    /** With the spare passcode this account must look as if it were not on the phone at all. */
    public static boolean hidesAccount(int account) {
        return active && !others.isEmpty() && account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT && others.contains(UserConfig.getInstance(account).getClientUserId());
    }

    /** For lists of accounts: logged in and not hidden. */
    public static boolean showsAccount(int account) {
        return UserConfig.getInstance(account).isClientActivated() && !hidesAccount(account);
    }

    public static int shownAccounts() {
        int count = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (showsAccount(a)) {
                count++;
            }
        }
        return count;
    }

    /** The list is fixed here, so that an account added later, with the spare passcode, does not vanish at once. */
    private static void hideOthers() {
        long shown = getAccount(), current = UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId();
        Set<Long> ids = new HashSet<>();
        if (shown != 0) {
            if (slotOf(shown) < 0) {
                shown = current; // the chosen account has logged out: at least the others must not appear
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                long id = UserConfig.getInstance(a).getClientUserId();
                if (UserConfig.getInstance(a).isClientActivated() && id != shown) {
                    ids.add(id);
                }
            }
        }
        HashSet<String> strings = new HashSet<>();
        for (Long id : ids) {
            strings.add(Long.toString(id));
        }
        prefs().edit().putStringSet(KEY_OTHERS, strings).putLong(KEY_BACK, current).commit();
        others = ids;
    }

    private static void showOthers() {
        int slot = slotOf(prefs().getLong(KEY_BACK, 0));
        boolean nothingHidden = others.isEmpty();
        others = Collections.emptySet();
        prefs().edit().remove(KEY_OTHERS).remove(KEY_BACK).commit();
        for (int a = 0; slot < 0 && a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                slot = a; // the account that was open has logged out
            }
        }
        if (!nothingHidden && slot >= 0) {
            select(slot);
        }
    }

    /** The app must never open on a hidden account. The screens follow in LaunchActivity.closeStaleScreens(). */
    public static void ensureAccount() {
        if (!hidesAccount(UserConfig.selectedAccount)) {
            return;
        }
        int slot = slotOf(getAccount());
        for (int a = 0; slot < 0 && a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (showsAccount(a)) {
                slot = a;
            }
        }
        for (int a = 0; slot < 0 && a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                slot = a; // the shown account has logged out: the login screen
            }
        }
        if (slot >= 0) {
            select(slot);
        }
    }

    private static void select(int account) {
        UserConfig.selectedAccount = account;
        UserConfig.getInstance(0).saveConfig(false);
    }

    private static Set<Long> readIds(String key) {
        Set<Long> ids = new HashSet<>();
        for (String s : prefs().getStringSet(key, Collections.emptySet())) {
            try {
                ids.add(Long.parseLong(s));
            } catch (NumberFormatException e) {
                FileLog.e(e);
            }
        }
        return ids;
    }

    // ---- hidden chats ----

    /** Everything that is hidden or may have to be hidden: chosen by the user and all encrypted chats. */
    private static ArrayList<Long> concealed(int account) {
        Set<Long> all = new HashSet<>(hiddenSet(account));
        all.addAll(Groups.touched(account));
        return new ArrayList<>(all);
    }

    public static ArrayList<Long> getHidden(int account) {
        return new ArrayList<>(hiddenSet(account));
    }

    public static void setHidden(int account, Collection<Long> dialogIds) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            return;
        }
        Set<Long> set = ConcurrentHashMap.newKeySet();
        set.addAll(dialogIds);
        hidden.put(userId, set);
        save(userId, set);
    }

    private static void save(long userId, Set<Long> set) {
        HashSet<String> strings = new HashSet<>();
        for (Long id : set) {
            strings.add(Long.toString(id));
        }
        prefs().edit().putStringSet(KEY_HIDDEN + userId, strings).apply();
    }

    private static Set<Long> hiddenSet(int account) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            return Collections.emptySet();
        }
        Set<Long> set = hidden.get(userId);
        if (set == null) {
            set = ConcurrentHashMap.newKeySet();
            for (String s : prefs().getStringSet(KEY_HIDDEN + userId, Collections.emptySet())) {
                try {
                    set.add(Long.parseLong(s));
                } catch (NumberFormatException e) {
                    FileLog.e(e);
                }
            }
            Set<Long> previous = hidden.putIfAbsent(userId, set);
            if (previous != null) {
                set = previous;
            }
        }
        return set;
    }

    /** A basic group that becomes a supergroup gets a new id and must stay hidden. */
    public static void onMigrated(int account, TLRPC.Chat chat) {
        if (chat == null || chat.migrated_to == null || chat.migrated_to.channel_id == 0) {
            return;
        }
        Set<Long> set = hiddenSet(account);
        if (set.contains(-chat.id) && set.add(-chat.migrated_to.channel_id)) {
            save(UserConfig.getInstance(account).getClientUserId(), set);
        }
    }

    /** The one question every hook asks: nothing here may show that the user has to do with this chat. */
    public static boolean hides(int account, long dialogId) {
        return active && (conceals(account, dialogId) || Bookmarks.isSecret(account, dialogId));
    }

    /**
     * The chat cannot even be opened or found. Not so for bookmarks: these are public channels, and if everybody finds them but this
     * phone does not, that alone gives the bookmark away. They look like channels the user has never been to.
     */
    private static boolean conceals(int account, long dialogId) {
        if (!active || dialogId == 0) {
            return false;
        }
        if (hidesAccount(account) || Groups.touched(account).contains(dialogId)) {
            return true;
        }
        Set<Long> set = hiddenSet(account);
        if (set.isEmpty()) {
            return false;
        }
        if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat chat = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            return chat != null && set.contains(chat.user_id);
        }
        return set.contains(dialogId);
    }

    public static boolean hidesObject(int account, Object object) {
        if (!active) {
            return false;
        }
        if (object instanceof TLRPC.User) {
            return hides(account, ((TLRPC.User) object).id);
        } else if (object instanceof TLRPC.Chat) {
            return hides(account, -((TLRPC.Chat) object).id);
        } else if (object instanceof TLRPC.EncryptedChat) {
            return hides(account, ((TLRPC.EncryptedChat) object).user_id);
        }
        return false;
    }

    /** The same for what Telegram's server has found among everything public. */
    public static boolean hidesFound(int account, Object object) {
        return object instanceof TLRPC.Chat ? conceals(account, -((TLRPC.Chat) object).id) : hidesObject(account, object);
    }

    /** Such a channel opens at its end, as for a stranger, and not where the user has stopped reading. */
    public static boolean forgetsPlace(int account, long dialogId) {
        return active && Bookmarks.isSecret(account, dialogId);
    }

    /** "Saved Messages" leave the lists, but the own profile has the same id and must open; what is encrypted is not shown in the chat. */
    private static boolean blocked(int account, long id) {
        return conceals(account, id) && (!Groups.isSafe(account, id) || hiddenSet(account).contains(id));
    }

    /** Encrypted files lie in "Saved Messages" as nameless documents: with the spare passcode the tab "Files" is empty. */
    public static boolean hidesFiles(int account, long dialogId, int mediaType) {
        return active && mediaType == MediaDataController.MEDIA_FILE && Groups.isSafe(account, dialogId) && Groups.touched(account).contains(dialogId);
    }

    public static int[] withoutFiles(int account, long dialogId, int[] counts) {
        if (hidesFiles(account, dialogId, MediaDataController.MEDIA_FILE)) {
            counts = counts.clone();
            counts[MediaDataController.MEDIA_FILE] = 0;
        }
        return counts;
    }

    /** Stops any screen of a hidden chat (messages, profile, topics) from opening by link, notification or search. */
    public static boolean blocks(BaseFragment fragment) {
        if (!active || fragment == null) {
            return false;
        }
        if (hidesAccount(fragment.getCurrentAccount())) {
            return true;
        }
        Bundle args = fragment.getArguments();
        if (args == null) {
            return false;
        }
        int account = fragment.getCurrentAccount();
        int encId = args.getInt("enc_id", 0);
        return blocked(account, args.getLong("user_id", 0))
                || conceals(account, -args.getLong("chat_id", 0))
                || blocked(account, args.getLong("dialog_id", 0))
                || encId != 0 && hides(account, DialogObject.makeEncryptedDialogId(encId));
    }

    // ---- lists ----

    public static ArrayList<TLRPC.Dialog> visible(int account, ArrayList<TLRPC.Dialog> dialogs) {
        if (!active) {
            return dialogs;
        }
        ArrayList<TLRPC.Dialog> result = new ArrayList<>(dialogs.size());
        for (int i = 0; i < dialogs.size(); i++) {
            TLRPC.Dialog dialog = dialogs.get(i);
            if (dialog == null || !hides(account, dialog.id)) {
                result.add(dialog);
            }
        }
        return result;
    }

    public static ArrayList<TLRPC.TL_topPeer> visibleHints(int account) {
        ArrayList<TLRPC.TL_topPeer> hints = MediaDataController.getInstance(account).hints;
        if (!active) {
            return hints;
        }
        ArrayList<TLRPC.TL_topPeer> result = new ArrayList<>(hints.size());
        for (int i = 0; i < hints.size(); i++) {
            if (!hides(account, DialogObject.getPeerDialogId(hints.get(i).peer))) {
                result.add(hints.get(i));
            }
        }
        return result;
    }

    /** For screens with lists of their own (calls, storage, exceptions): whatever belongs to a hidden chat goes. */
    public static <T> void removeHidden(int account, Collection<T> list, java.util.function.ToLongFunction<T> dialogId) {
        if (active && list != null) {
            list.removeIf(item -> hides(account, dialogId.applyAsLong(item)));
        }
    }

    public static ArrayList<TLRPC.TL_contact> visibleContacts(int account) {
        ArrayList<TLRPC.TL_contact> contacts = ContactsController.getInstance(account).contacts;
        if (!active || contacts == null) {
            return contacts;
        }
        contacts = new ArrayList<>(contacts);
        removeHidden(account, contacts, contact -> contact.user_id);
        return contacts;
    }

    public static LongSparseIntArray visibleBlocked(int account) {
        LongSparseIntArray blocked = MessagesController.getInstance(account).blockePeers;
        if (!active) {
            return blocked;
        }
        LongSparseIntArray result = new LongSparseIntArray();
        for (int i = 0; i < blocked.size(); i++) {
            if (!hides(account, blocked.keyAt(i))) {
                result.put(blocked.keyAt(i), blocked.valueAt(i));
            }
        }
        return result;
    }

    /** What is shown of a saved list (a folder, an exception of privacy); after editing it needs {@link #keepHidden}. */
    public static ArrayList<Long> visibleIds(int account, ArrayList<Long> ids) {
        if (!active || ids == null) {
            return ids;
        }
        ArrayList<Long> result = new ArrayList<>(ids);
        removeHidden(account, result, id -> id);
        return result;
    }

    /** The edited list with the hidden chats of the old one: they must not get lost because nobody saw them. */
    public static ArrayList<Long> keepHidden(int account, ArrayList<Long> before, ArrayList<Long> edited) {
        if (!active || before == null) {
            return edited;
        }
        ArrayList<Long> result = new ArrayList<>(edited);
        for (Long id : before) {
            if (hides(account, id) && !result.contains(id)) {
                result.add(id);
            }
        }
        return result;
    }

    /** The history of the browser belongs to no chat, so with the spare passcode only what was opened with it is shown. */
    public static boolean hidesVisit(long time) {
        return active && time < prefs().getLong(KEY_SINCE, Long.MAX_VALUE);
    }

    public static <T> ArrayList<T> visibleVisits(ArrayList<T> visits, java.util.function.ToLongFunction<T> time) {
        if (!active || visits == null) {
            return visits;
        }
        ArrayList<T> result = new ArrayList<>(visits);
        result.removeIf(visit -> hidesVisit(time.applyAsLong(visit)));
        return result;
    }

    public static void removeHiddenMessages(int account, Collection<MessageObject> messages) {
        if (!active || messages == null) {
            return;
        }
        for (Iterator<MessageObject> it = messages.iterator(); it.hasNext(); ) {
            MessageObject message = it.next();
            if (message != null && message.messageOwner != null && hides(account, message.getDialogId())) {
                it.remove();
            }
        }
    }

    /** Encrypted notes pinned in "Saved Messages": the bar above the chat must not point to what is not in the chat. */
    public static boolean removePinned(Collection<Integer> ids, java.util.Map<Integer, MessageObject> objects) {
        if (!active) {
            return false;
        }
        int before = objects.size();
        for (Iterator<java.util.Map.Entry<Integer, MessageObject>> it = objects.entrySet().iterator(); it.hasNext(); ) {
            java.util.Map.Entry<Integer, MessageObject> e = it.next();
            if (e.getValue() != null && Groups.isOurs(e.getValue().messageOwner)) {
                ids.remove(e.getKey());
                it.remove();
            }
        }
        return objects.size() < before;
    }

    public static void removeHiddenUnread(int account, LongSparseArray<Integer> dialogs, ArrayList<TLRPC.Message> messages,
                                          ArrayList<MessageObject> push, Collection<NotificationsController.StoryNotification> stories) {
        if (!active) {
            return;
        }
        if (dialogs != null) {
            for (int i = dialogs.size() - 1; i >= 0; i--) {
                if (hides(account, dialogs.keyAt(i))) {
                    dialogs.removeAt(i);
                }
            }
        }
        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                TLRPC.Message message = messages.get(i);
                if (message != null && hides(account, MessageObject.getDialogId(message))) {
                    messages.remove(i);
                }
            }
        }
        removeHiddenMessages(account, push);
        if (stories != null) {
            for (Iterator<NotificationsController.StoryNotification> it = stories.iterator(); it.hasNext(); ) {
                if (hides(account, it.next().dialogId)) {
                    it.remove();
                }
            }
        }
    }
}
