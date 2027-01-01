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

public final class Duress {

    private static final String KEY_HASH = "duress_hash";
    private static final String KEY_SALT = "duress_salt";
    private static final String KEY_ACTIVE = "duress_active";
    private static final String KEY_HIDDEN = "duress_hidden_";
    private static final String KEY_ACCOUNT = "duress_account";
    private static final String KEY_OTHERS = "duress_others";
    private static final String KEY_BACK = "duress_back";
    private static final String KEY_SINCE = "duress_since";

    private static final ConcurrentHashMap<Long, Set<Long>> hidden = new ConcurrentHashMap<>();
    private static volatile boolean active;
    private static volatile Set<Long> others = Collections.emptySet();

    static {
        SharedPreferences p = prefs();
        if (p.contains("duress_mode") || p.contains("duress_hash_clean")) {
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

    public static boolean isConfigured() {
        return prefs().contains(KEY_HASH);
    }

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

    public static void removePasscode() {
        prefs().edit().remove(KEY_HASH).remove(KEY_SALT).commit();
        Erase.forgetLists();
        setActive(false);
    }

    public static void clear() {
        prefs().edit().clear().commit();
        Extras.forgetFeed();
        hidden.clear();
        Hidden.clear();
        others = Collections.emptySet();
        if (active) {
            active = false;
            refreshColors();
        }
    }

    private static void refreshColors() {
        if (!Extras.cyberChosen()) {
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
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

    public static boolean confirm(String passcode) {
        return active ? matches(passcode) : SharedConfig.checkPasscode(passcode);
    }

    private static void setActive(boolean value) {
        if (active == value) {
            return;
        }
        if (value) {
            Hidden.close();
            Erase.begin();
            Cache.onSpare();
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
            MediaController.getInstance().cryptogramStop();
            VoIPService call = VoIPService.getSharedInstance();
            if (call != null && (hidesAccount(call.getAccount()) || hides(call.getAccount(), call.getCallerId()))) {
                call.hangUp();
            }
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                ContactsController.getInstance(a).checkAppAccount();
                Groups.refreshPreviews(a);
                refresh(a);
            }
        }
        refreshWidgets();
        org.telegram.messenger.TelegramMediaSession.cryptogramReset();
    }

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

    private static boolean hiding(int account) {
        return active || Hidden.any(account);
    }

    static void refreshHidden(int account) {
        refresh(account);
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> MessagesStorage.getInstance(account).resetAllUnreadCounters(false));
        MessagesController.getInstance(account).getSavedMessagesController().cryptogramRefresh();
        MediaDataController.getInstance(account).buildShortcuts();
        refreshWidgets();
        org.telegram.messenger.TelegramMediaSession.cryptogramReset();
    }

    private static void refresh(int account) {
        if (hiding(account)) {
            NotificationsController.getInstance(account).cryptogramForgetHidden();
        }
        MessagesController.getInstance(account).sortDialogs(new LongSparseArray<>());
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.reloadHints);
        MessagesStorage.getInstance(account).loadUnreadMessages();
        MessagesStorage.getInstance(account).updateWidgetsOf(concealed(account));
        ContactsController.getInstance(account).loadContacts(true, 0);
    }

    static void onTouched(int account) {
        if (active) {
            AndroidUtilities.runOnUIThread(() -> refresh(account));
        }
    }

    public static boolean takeScreensStale() {
        boolean result = screensStale;
        screensStale = false;
        return result;
    }

    static void setScreensStale() {
        screensStale = true;
    }

    static boolean covered() {
        return active || SharedConfig.appLocked;
    }

    private static final Set<Dialog> windows = Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private static final Set<Dialog> covered = Collections.newSetFromMap(new java.util.WeakHashMap<>());

    public static void opened(Dialog window) {
        windows.add(window);
        cover(window);
    }

    public static void cover(Dialog window) {
        final org.telegram.ui.LaunchActivity activity = org.telegram.ui.LaunchActivity.instance;
        if (activity == null || window.getWindow() == null) {
            return;
        }
        final int secure = android.view.WindowManager.LayoutParams.FLAG_SECURE;
        if ((activity.getWindow().getAttributes().flags & secure) != 0) {
            if ((window.getWindow().getAttributes().flags & secure) == 0) {
                window.getWindow().addFlags(secure);
                covered.add(window);
            }
        } else if (covered.remove(window)) {
            window.getWindow().clearFlags(secure);
        }
    }

    public static void closeWindows() {
        for (Dialog window : new ArrayList<>(windows)) {
            try {
                if (!window.isShowing()) {
                    continue;
                }
                if (window.getWindow() != null) {
                    window.getWindow().getDecorView().setVisibility(View.INVISIBLE);
                }
                if (window instanceof BottomSheet) {
                    ((BottomSheet) window).dismissInternal();
                } else {
                    window.dismiss();
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        windows.clear();
    }

    public static long getAccount() {
        return prefs().getLong(KEY_ACCOUNT, 0);
    }

    public static void setAccount(long userId) {
        prefs().edit().putLong(KEY_ACCOUNT, userId).commit();
    }

    public static int slotOf(long userId) {
        for (int a = 0; userId != 0 && a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && UserConfig.getInstance(a).getClientUserId() == userId) {
                return a;
            }
        }
        return -1;
    }

    public static boolean hidesAccount(int account) {
        return active && !others.isEmpty() && account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT && others.contains(UserConfig.getInstance(account).getClientUserId());
    }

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

    private static void hideOthers() {
        long shown = getAccount(), current = UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId();
        Set<Long> ids = new HashSet<>();
        if (shown != 0) {
            if (slotOf(shown) < 0) {
                shown = current;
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
                slot = a;
            }
        }
        if (!nothingHidden && slot >= 0) {
            select(slot);
        }
    }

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
                slot = a;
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

    private static ArrayList<Long> concealed(int account) {
        Set<Long> all = new HashSet<>(hiddenSet(account));
        all.addAll(Groups.touched(account));
        all.addAll(Hidden.ids(account));
        return new ArrayList<>(all);
    }

    public static ArrayList<Long> getHidden(int account) {
        final ArrayList<Long> ids = new ArrayList<>(hiddenSet(account));
        ids.removeIf(id -> Hidden.hides(account, id));
        return ids;
    }

    public static void setHidden(int account, Collection<Long> dialogIds) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            return;
        }
        Set<Long> set = ConcurrentHashMap.newKeySet();
        set.addAll(dialogIds);
        for (Long id : hiddenSet(account)) {
            if (Hidden.hides(account, id)) {
                set.add(id);
            }
        }
        hidden.put(userId, set);
        save(userId, set);
    }

    static void hide(int account, Collection<Long> dialogIds) {
        final Set<Long> set = hiddenSet(account);
        if (set.addAll(dialogIds)) {
            save(UserConfig.getInstance(account).getClientUserId(), set);
        }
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

    public static void onMigrated(int account, TLRPC.Chat chat) {
        if (chat == null || chat.migrated_to == null || chat.migrated_to.channel_id == 0) {
            return;
        }
        Erase.onMigrated(account, -chat.id, chat.migrated_to);
        Hidden.onMigrated(account, -chat.id, -chat.migrated_to.channel_id);
        Set<Long> set = hiddenSet(account);
        if (set.contains(-chat.id) && set.add(-chat.migrated_to.channel_id)) {
            save(UserConfig.getInstance(account).getClientUserId(), set);
        }
    }

    public static boolean hides(int account, long dialogId) {
        return Hidden.hides(account, dialogId) || active && (conceals(account, dialogId) || Bookmarks.isSecret(account, dialogId));
    }

    public static boolean refuses(int account, long dialogId) {
        return hides(account, dialogId) && (active || !Hidden.allows(account, dialogId));
    }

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
        if (!hiding(account)) {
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

    public static boolean hidesFound(int account, Object object) {
        return object instanceof TLRPC.Chat ? conceals(account, -((TLRPC.Chat) object).id) || Hidden.hides(account, -((TLRPC.Chat) object).id) : hidesObject(account, object);
    }

    public static boolean forgetsPlace(int account, long dialogId) {
        return active && Bookmarks.isSecret(account, dialogId);
    }

    private static boolean blocked(int account, long id) {
        return conceals(account, id) && (!Groups.isSafe(account, id) || hiddenSet(account).contains(id));
    }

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

    public static boolean blocks(BaseFragment fragment) {
        if (fragment == null) {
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
        if (!Hidden.allows(account, args.getLong("user_id", 0)) || !Hidden.allows(account, -args.getLong("chat_id", 0))
                || !Hidden.allows(account, args.getLong("dialog_id", 0)) || encId != 0 && !Hidden.allows(account, DialogObject.makeEncryptedDialogId(encId))) {
            return true;
        }
        return active && (blocked(account, args.getLong("user_id", 0))
                || conceals(account, -args.getLong("chat_id", 0))
                || blocked(account, args.getLong("dialog_id", 0))
                || encId != 0 && hides(account, DialogObject.makeEncryptedDialogId(encId)));
    }

    public static ArrayList<TLRPC.Dialog> visible(int account, ArrayList<TLRPC.Dialog> dialogs) {
        if (!hiding(account)) {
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

    public static ArrayList<org.telegram.tgnet.tl.TL_stories.PeerStories> visibleStories(int account, ArrayList<org.telegram.tgnet.tl.TL_stories.PeerStories> stories) {
        if (!hiding(account)) {
            return stories;
        }
        final ArrayList<org.telegram.tgnet.tl.TL_stories.PeerStories> result = new ArrayList<>(stories);
        removeHidden(account, result, story -> DialogObject.getPeerDialogId(story.peer));
        return result;
    }

    public static boolean hidesSome(int account) {
        return hiding(account);
    }

    public static ArrayList<TLRPC.Message> visibleFound(int account, ArrayList<TLRPC.Message> messages) {
        if (!hiding(account) || messages == null) {
            return messages;
        }
        ArrayList<TLRPC.Message> result = new ArrayList<>(messages);
        removeHidden(account, result, MessageObject::getDialogId);
        return result;
    }

    public static ArrayList<TLRPC.Peer> visiblePeers(int account, ArrayList<TLRPC.Peer> peers) {
        if (!hiding(account) || peers == null) {
            return peers;
        }
        ArrayList<TLRPC.Peer> result = new ArrayList<>(peers);
        result.removeIf(peer -> hidesFound(account, MessagesController.getInstance(account).getUserOrChat(DialogObject.getPeerDialogId(peer))));
        return result;
    }

    public static ArrayList<TLRPC.TL_topPeer> visibleHints(int account) {
        return visibleHints(account, MediaDataController.getInstance(account).hints);
    }

    public static ArrayList<TLRPC.TL_topPeer> visibleHints(int account, ArrayList<TLRPC.TL_topPeer> hints) {
        if (!hiding(account)) {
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

    public static <T> void removeHidden(int account, Collection<T> list, java.util.function.ToLongFunction<T> dialogId) {
        if (hiding(account) && list != null) {
            list.removeIf(item -> hides(account, dialogId.applyAsLong(item)));
        }
    }

    public static ArrayList<TLRPC.TL_contact> visibleContacts(int account) {
        ArrayList<TLRPC.TL_contact> contacts = ContactsController.getInstance(account).contacts;
        if (!hiding(account) || contacts == null) {
            return contacts;
        }
        contacts = new ArrayList<>(contacts);
        removeHidden(account, contacts, contact -> contact.user_id);
        return contacts;
    }

    public static LongSparseIntArray visibleBlocked(int account) {
        LongSparseIntArray blocked = MessagesController.getInstance(account).blockePeers;
        if (!hiding(account)) {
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

    public static int visibleBlockedCount(int account) {
        final MessagesController controller = MessagesController.getInstance(account);
        return controller.totalBlockedCount <= 0 ? controller.totalBlockedCount : Math.max(0, controller.totalBlockedCount - controller.blockePeers.size() + visibleBlocked(account).size());
    }

    public static ArrayList<Long> visibleIds(int account, ArrayList<Long> ids) {
        if (!hiding(account) || ids == null) {
            return ids;
        }
        ArrayList<Long> result = new ArrayList<>(ids);
        removeHidden(account, result, id -> id);
        return result;
    }

    public static ArrayList<Long> keepHidden(int account, ArrayList<Long> before, ArrayList<Long> edited) {
        if (!hiding(account) || before == null) {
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
        if (!hiding(account) || messages == null) {
            return;
        }
        for (Iterator<MessageObject> it = messages.iterator(); it.hasNext(); ) {
            MessageObject message = it.next();
            if (message != null && message.messageOwner != null && hides(account, message.getDialogId())) {
                it.remove();
            }
        }
    }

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
        if (!hiding(account)) {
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
