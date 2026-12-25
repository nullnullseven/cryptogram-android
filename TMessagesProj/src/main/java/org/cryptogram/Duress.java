package org.cryptogram;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;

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
 * Spare passcodes. The first opens the app with chosen chats hidden. The second also removes every trace of
 * Cryptogram: locks, warnings, settings and all chats where encryption has ever been used.
 *
 * The mode survives a restart of the app and ends only when the main passcode is entered on the lock screen.
 * This protects against a person looking through the app. It does not protect against forensic analysis:
 * hidden chats stay in the local Telegram database and on Telegram's servers.
 */
public final class Duress {

    /** Kinds of the spare passcode, and the modes they open. */
    public static final int OFF = 0, HIDE = 1, CLEAN = 2;

    private static final String KEY_HASH = "duress_hash";
    private static final String KEY_SALT = "duress_salt";
    /** Written by older versions, which had only one mode. */
    private static final String KEY_ACTIVE = "duress_active";
    private static final String KEY_MODE = "duress_mode";
    private static final String KEY_HIDDEN = "duress_hidden_";

    private static final ConcurrentHashMap<Long, Set<Long>> hidden = new ConcurrentHashMap<>();
    private static volatile int mode = prefs().getInt(KEY_MODE, prefs().getBoolean(KEY_ACTIVE, false) ? HIDE : OFF);
    private static volatile boolean screensStale;

    private Duress() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram", Activity.MODE_PRIVATE);
    }

    // ---- passcode ----

    private static String key(String name, int kind) {
        return kind == CLEAN ? name + "_clean" : name;
    }

    public static boolean isConfigured(int kind) {
        return prefs().contains(key(KEY_HASH, kind));
    }

    public static boolean isConfigured() {
        return isConfigured(HIDE) || isConfigured(CLEAN);
    }

    /** True while the app is open with any of the spare passcodes. */
    public static boolean isActive() {
        return mode != OFF;
    }

    /** True while the app has to look like the usual Telegram. */
    public static boolean isClean() {
        return mode == CLEAN;
    }

    public static int mode() {
        return mode;
    }

    public static void setPasscode(int kind, String passcode) {
        byte[] salt = new byte[16];
        Utilities.random.nextBytes(salt);
        prefs().edit()
                .putString(key(KEY_SALT, kind), Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(key(KEY_HASH, kind), hash(passcode, salt))
                .commit();
    }

    /** Turns a spare passcode off. The list of chats is kept. */
    public static void removePasscode(int kind) {
        prefs().edit().remove(key(KEY_HASH, kind)).remove(key(KEY_SALT, kind)).commit();
        if (mode == kind) {
            setMode(OFF);
        }
    }

    public static void removePasscodes() {
        removePasscode(HIDE);
        removePasscode(CLEAN);
    }

    /** Everything is forgotten: used when the last account logs out. */
    public static void clear() {
        prefs().edit().clear().commit();
        hidden.clear();
        mode = OFF;
    }

    public static boolean matches(String passcode) {
        return matches(HIDE, passcode) || matches(CLEAN, passcode);
    }

    /** A new passcode of this kind (OFF is the main one) must differ from all the others. */
    public static boolean isTaken(int kind, String passcode) {
        return kind != OFF && SharedConfig.checkPasscode(passcode)
                || kind != HIDE && matches(HIDE, passcode)
                || kind != CLEAN && matches(CLEAN, passcode);
    }

    private static boolean matches(int kind, String passcode) {
        SharedPreferences p = prefs();
        String expected = p.getString(key(KEY_HASH, kind), null);
        String salt = p.getString(key(KEY_SALT, kind), null);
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
            setMode(OFF);
            return true;
        }
        if (matches(HIDE, passcode)) {
            setMode(HIDE);
            return true;
        }
        if (matches(CLEAN, passcode)) {
            setMode(CLEAN);
            return true;
        }
        return false;
    }

    /** Confirmation inside the open app: never switches the mode. */
    public static boolean confirm(String passcode) {
        final int now = mode;
        return now != OFF ? matches(now, passcode) : SharedConfig.checkPasscode(passcode);
    }

    private static void setMode(int value) {
        final int before = mode;
        if (before == value) {
            return;
        }
        mode = value;
        prefs().edit().putInt(KEY_MODE, value).remove(KEY_ACTIVE).commit();
        screensStale = true;
        if (value != OFF) {
            // music or a voice message from a hidden chat would keep showing its name
            MediaController.getInstance().cleanupPlayer(true, true);
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                if (before == CLEAN || value == CLEAN) {
                    // the last messages in the chat list keep the text they were made with
                    Groups.refreshPreviews(a);
                }
                refresh(a);
            }
        }
    }

    private static void refresh(int account) {
        // a non-null argument makes sorting work even while the main screen is paused
        MessagesController.getInstance(account).sortDialogs(new LongSparseArray<>());
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.reloadHints);
        // rebuilds notifications and the unread counter from the database
        MessagesStorage.getInstance(account).loadUnreadMessages();
        MessagesStorage.getInstance(account).updateWidgetsOf(concealed(account));
    }

    /** An encrypted message has come to a chat that had none before: in the clean mode the chat has to go. */
    static void onTouched(int account) {
        if (mode == CLEAN) {
            AndroidUtilities.runOnUIThread(() -> refresh(account));
        }
    }

    /** True once after the mode has changed: screens opened before that must be closed. */
    public static boolean takeScreensStale() {
        boolean result = screensStale;
        screensStale = false;
        return result;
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

    /** The one question every hook asks. */
    public static boolean hides(int account, long dialogId) {
        if (mode == OFF || dialogId == 0) {
            return false;
        }
        if (mode == CLEAN && Groups.touched(account).contains(dialogId)) {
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
        if (mode == OFF) {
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

    /** Stops any screen of a hidden chat (messages, profile, topics) from opening by link, notification or search. */
    public static boolean blocks(BaseFragment fragment) {
        if (mode == OFF || fragment == null) {
            return false;
        }
        Bundle args = fragment.getArguments();
        if (args == null) {
            return false;
        }
        int account = fragment.getCurrentAccount();
        int encId = args.getInt("enc_id", 0);
        return hides(account, args.getLong("user_id", 0))
                || hides(account, -args.getLong("chat_id", 0))
                || hides(account, args.getLong("dialog_id", 0))
                || encId != 0 && hides(account, DialogObject.makeEncryptedDialogId(encId));
    }

    // ---- lists ----

    public static ArrayList<TLRPC.Dialog> visible(int account, ArrayList<TLRPC.Dialog> dialogs) {
        if (mode == OFF) {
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
        if (mode == OFF) {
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

    public static void removeHiddenMessages(int account, Collection<MessageObject> messages) {
        if (mode == OFF || messages == null) {
            return;
        }
        for (Iterator<MessageObject> it = messages.iterator(); it.hasNext(); ) {
            MessageObject message = it.next();
            if (message != null && message.messageOwner != null && hides(account, message.getDialogId())) {
                it.remove();
            }
        }
    }

    public static void removeHiddenUnread(int account, LongSparseArray<Integer> dialogs, ArrayList<TLRPC.Message> messages,
                                          ArrayList<MessageObject> push, Collection<NotificationsController.StoryNotification> stories) {
        if (mode == OFF) {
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
