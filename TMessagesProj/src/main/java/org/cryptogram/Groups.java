package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class Groups {

    public static final int MAX_MEMBERS = 50;

    private static final Pattern IN_PUSH = Pattern.compile("cgm1[HKDMSALEXP][0-9A-Za-z]{12,}");

    private static final ConcurrentHashMap<Long, GroupCrypto> cryptos = new ConcurrentHashMap<>();
    private static final DispatchQueue queue = new DispatchQueue("cryptogram");
    private static final Map<String, Opened> shown = new LinkedHashMap<String, Opened>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, Opened> eldest) {
            return size() > 500;
        }
    };
    private static final Map<String, Map<Integer, TLRPC.Message>> waiting = new HashMap<>();
    private static final Map<String, Long> searched = new ConcurrentHashMap<>();
    private static final Map<String, Members> membersCache = new ConcurrentHashMap<>();

    private static final class Opened {
        final String text;
        final FileCrypto.Info file;
        final boolean ok;
        Opened(String text, FileCrypto.Info file, boolean ok) { this.text = text; this.file = file; this.ok = ok; }
    }

    private static final class Members {
        long time;
        Set<Long> ids;
    }

    private Groups() {}

    static GroupCrypto crypto(int account) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            return null;
        }
        GroupCrypto crypto = cryptos.get(userId);
        if (crypto == null) {
            synchronized (cryptos) {
                crypto = cryptos.get(userId);
                if (crypto == null) {
                    long since = android.os.SystemClock.elapsedRealtime() - storeFailed;
                    if (storeFailed != 0 && since < 10_000) {
                        return null;
                    }
                    try {
                        crypto = new GroupCrypto(CryptoDb.open(ApplicationLoader.applicationContext, userId), userId);
                        cryptos.put(userId, crypto);
                        storeFailed = 0;
                    } catch (Throwable e) {
                        FileLog.e(e);
                        storeFailed = android.os.SystemClock.elapsedRealtime();
                        return null;
                    }
                }
            }
        }
        return crypto;
    }

    private static long storeFailed;

    static long now(int account) {
        return ConnectionsManager.getInstance(account).getCurrentTime();
    }

    private static boolean supported(int account, long dialogId) {
        return DialogObject.isChatDialog(dialogId) || DialogObject.isUserDialog(dialogId);
    }

    static boolean isSafe(int account, long dialogId) {
        return dialogId != 0 && dialogId == UserConfig.getInstance(account).getClientUserId();
    }

    public static boolean available(int account, long dialogId) {
        if (isSafe(account, dialogId)) {
            return true;
        }
        if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
            return supported(account, dialogId) && !UserObject.isDeleted(user) && !UserObject.isBot(user) && !UserObject.isUserSelf(user) && !user.support
                    && !UserObject.isReplyUser(user) && !UserObject.isAnonymous(user) && !UserObject.isService(dialogId)
                    && dialogId != UserObject.VERIFY && dialogId != UserObject.OAUTH;
        }
        if (!DialogObject.isChatDialog(dialogId)) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        return chat != null && !ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isPublic(chat) && !chat.gigagroup
                && !ChatObject.isMonoForum(chat) && !ChatObject.isNotInChat(chat) && chat.migrated_to == null;
    }

    private static final Map<String, Boolean> lockCache = new ConcurrentHashMap<>();

    public static boolean isLocked(int account, long dialogId) {
        return !(Duress.isActive() && isSafe(account, dialogId)) && lockClosed(account, dialogId);
    }

    public static boolean keepsDraft(int account, long dialogId) {
        return lockClosed(account, dialogId);
    }

    private static boolean lockClosed(int account, long dialogId) {
        if (!supported(account, dialogId)) {
            return false;
        }
        String key = UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
        Boolean value = lockCache.get(key);
        if (value == null) {
            GroupCrypto crypto = crypto(account);
            value = prefs().getBoolean("lock_" + key, false);
            if (crypto != null || value) {
                lockCache.put(key, value);
            }
        }
        return value;
    }

    private static void setLocked(int account, long dialogId, boolean value) {
        String key = UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
        prefs().edit().putBoolean("lock_" + key, value).commit();
        lockCache.put(key, value);
        touched(account).add(dialogId);
    }

    private static final ConcurrentHashMap<Long, Set<Long>> touched = new ConcurrentHashMap<>();

    static Set<Long> touched(int account) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        Set<Long> set = touched.get(userId);
        if (set == null) {
            set = ConcurrentHashMap.newKeySet();
            for (String key : prefs().getAll().keySet()) {
                for (String prefix : new String[]{"lock_" + userId + "/", "seen_" + userId + "/"}) {
                    if (key.startsWith(prefix)) {
                        set.add(Long.parseLong(key.substring(prefix.length())));
                    }
                }
            }
            Set<Long> previous = touched.putIfAbsent(userId, set);
            if (previous != null) {
                set = previous;
            }
        }
        return set;
    }

    private static void touch(int account, long dialogId) {
        if (supported(account, dialogId) && touched(account).add(dialogId)) {
            prefs().edit().putBoolean("seen_" + UserConfig.getInstance(account).getClientUserId() + "/" + dialogId, true).apply();
            Duress.onTouched(account);
        }
    }

    public static boolean hidesScreen(int account, long dialogId) {
        return Hidden.hides(account, dialogId) || !Extras.lockedShots() && opens(account, dialogId);
    }

    public static boolean marks(int account, long dialogId) {
        return Extras.simpleLook() && opens(account, dialogId);
    }

    private static android.graphics.drawable.Drawable listLock;

    public static android.graphics.drawable.Drawable listLock(int color) {
        if (listLock == null) {
            listLock = ApplicationLoader.applicationContext.getResources().getDrawable(R.drawable.cryptogram_list_lock).mutate();
        }
        listLock.setColorFilter(new android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN));
        return listLock;
    }

    static boolean opens(int account, long dialogId) {
        return !Duress.isActive() && isLocked(account, dialogId);
    }

    static android.content.SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_groups", Activity.MODE_PRIVATE);
    }

    static List<Long> lockedChats(int account) {
        String prefix = "lock_" + UserConfig.getInstance(account).getClientUserId() + "/";
        List<Long> result = new ArrayList<>();
        for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
            if (e.getKey().startsWith(prefix) && Boolean.TRUE.equals(e.getValue())) {
                result.add(Long.parseLong(e.getKey().substring(prefix.length())));
            }
        }
        return result;
    }

    static void restoreLock(int account, long dialogId) {
        if (supported(account, dialogId) && !prefs().contains("lock_" + UserConfig.getInstance(account).getClientUserId() + "/" + dialogId)) {
            setLocked(account, dialogId, true);
        }
    }

    static void closeLock(int account, long dialogId) {
        if (supported(account, dialogId) && !isSafe(account, dialogId) && !isLocked(account, dialogId)) {
            setLocked(account, dialogId, true);
        }
    }

    private static String lockKey(int account, long dialogId) {
        return "lock_" + UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
    }

    public static void onMigrated(int account, TLRPC.Chat chat) {
        if (chat.migrated_to == null || chat.migrated_to.channel_id == 0) {
            return;
        }
        long next = -chat.migrated_to.channel_id;
        if (touched(account).contains(-chat.id)) {
            touch(account, next);
        }
        if (prefs().getBoolean(lockKey(account, -chat.id), false) && !prefs().contains(lockKey(account, next))) {
            setLocked(account, next, true);
        }
        if (touched(account).contains(-chat.id) && prefs().getBoolean(lockKey(account, next), false) && moved.add(lockKey(account, next))) {
            queue.postRunnable(() -> move(account, -chat.id, next));
        }
    }

    private static final Set<String> moved = ConcurrentHashMap.newKeySet();

    private static void move(int account, long from, long to) {
        GroupCrypto crypto = crypto(account);
        if (crypto == null) {
            moved.remove(lockKey(account, to));
            return;
        }
        if (!crypto.move(from, to)) {
            return;
        }
        String chat = account + "/" + to + "/";
        synchronized (shown) {
            shown.keySet().removeIf(key -> key.startsWith(chat));
        }
        searched.keySet().removeIf(key -> key.startsWith(chat));
        AndroidUtilities.runOnUIThread(() -> {
            retryWaiting(account, to);
            tellChanged(account, to);
        });
        handOut(account, to);
    }

    public static void onDeleting(int account, org.telegram.SQLite.SQLiteDatabase database, long dialogId, String condition) {
        try {
            if (dialogId != 0 && !prefs().contains(lockKey(account, dialogId))) {
                return;
            }
            if (dialogId == 0) {
                boolean any = false;
                for (String key : prefs().getAll().keySet()) {
                    any |= key.startsWith("lock_" + UserConfig.getInstance(account).getClientUserId() + "/");
                }
                if (!any) {
                    return;
                }
            }
            Set<String> texts = new HashSet<>();
            for (String table : dialogId == 0 ? new String[]{"messages_v2"} : new String[]{"messages_v2", "messages_topics"}) {
                org.telegram.SQLite.SQLiteCursor cursor = database.queryFinalized("SELECT data, uid FROM " + table + " WHERE "
                        + (dialogId == 0 ? "is_channel = 0" : "uid = " + dialogId) + (condition == null ? "" : " AND " + condition));
                try {
                    while (cursor.next()) {
                        org.telegram.tgnet.NativeByteBuffer data = cursor.byteBufferValue(0);
                        if (data == null) {
                            continue;
                        }
                        if (dialogId == 0 && !prefs().contains(lockKey(account, cursor.longValue(1)))) {
                            data.reuse();
                            continue;
                        }
                        TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                        if (isOurs(message) && message.fwd_from == null && GroupCrypto.isMessage(message.message)) {
                            texts.add(message.message);
                        }
                    }
                } finally {
                    cursor.dispose();
                }
            }
            if (!texts.isEmpty()) {
                queue.postRunnable(() -> forget(account, texts));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void forgetLater(int account, Set<String> texts) {
        queue.postRunnable(() -> forget(account, texts));
    }

    private static void forget(int account, Set<String> texts) {
        GroupCrypto crypto = crypto(account);
        if (crypto == null) {
            return;
        }
        try {
            for (byte[] file : crypto.forget(texts)) {
                FileCrypto.Info info = FileCrypto.Info.decode(file);
                if (info != null) {
                    Media.delete(info);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        synchronized (shown) {
            for (Iterator<String> it = shown.keySet().iterator(); it.hasNext(); ) {
                String key = it.next();
                if (texts.contains(key.substring(key.lastIndexOf('/') + 1))) {
                    it.remove();
                }
            }
        }
    }

    static void forgetChat(int account, long dialogId) {
        queue.postRunnable(() -> {
            GroupCrypto crypto = crypto(account);
            if (crypto == null) {
                return;
            }
            try {
                for (byte[] file : crypto.forgetChat(dialogId)) {
                    FileCrypto.Info info = FileCrypto.Info.decode(file);
                    if (info != null) {
                        Media.delete(info);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            String chat = account + "/" + dialogId + "/";
            synchronized (shown) {
                shown.keySet().removeIf(key -> key.startsWith(chat));
            }
            searched.keySet().removeIf(key -> key.startsWith(chat));
        });
    }

    static void forgetShown() {
        synchronized (shown) {
            shown.clear();
        }
        searched.clear();
    }

    public static boolean isOurs(TLRPC.Message message) {
        return message != null && message.action == null && GroupCrypto.isOurs(message.message);
    }

    private static String digest(String text) {
        return Base62.encode(GroupCrypto.sha(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    public static CharSequence show(int account, TLRPC.Message message) {
        if (!isOurs(message)) {
            return null;
        }
        String text = message.message;
        long dialogId = MessageObject.getDialogId(message);
        char type = text.charAt(GroupCrypto.PREFIX.length());
        touch(account, dialogId);
        Opened result = null;
        try {
            result = process(account, dialogId, message);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (Duress.isActive()) {
            return org.telegram.messenger.LocaleController.getString(R.string.Message);
        }
        if (!GroupCrypto.isMessage(text)) {
            String name = senderName(account, message);
            GroupCrypto crypto = crypto(account);
            String id = digest(text);
            if (type == 'P') {
                return "📱 " + t("msg.pairing");
            } else if (crypto != null && crypto.flag("linked/" + id)) {
                return "📱 " + t("msg.linked", name);
            } else if (crypto != null && crypto.flag("dropped/" + id)) {
                return "📱 " + t("msg.dropped", name);
            } else if (crypto != null && crypto.flag("blocked/" + id)) {
                return "⛔ " + t("msg.blocked", name);
            } else if (crypto != null && crypto.flag("changed/" + id)) {
                return "⚠️ " + t("msg.newKey", name);
            } else if (type == 'H' || crypto != null && crypto.flag("first/" + id)) {
                String joined = crypto == null ? null : crypto.secret("joined/" + id);
                return "🔑 " + t("msg.joined", joined == null ? name : names(account, joined));
            }
            return t("msg.keys");
        }
        boolean open = isLocked(account, dialogId) || type == 'M' && isSafe(account, dialogId);
        if (!open) {
            if (type == 'M' && message.fwd_from == null && !message.out && DialogObject.isUserDialog(dialogId) && available(account, dialogId)) {
                GroupCrypto crypto = crypto(account);
                if (crypto != null && !crypto.isJoined(dialogId)) {
                    return "🔒 " + t("msg.pressLock");
                }
            }
            return "🔒 " + text.substring(0, 16) + "…";
        }
        if (result != null && result.file != null && TextUtils.isEmpty(result.text)) {
            if (message instanceof Media.Shown) {
                return null;
            }
            return "🔒 " + t("msg.file");
        }
        if (result != null) {
            return result.text;
        }
        if (type == 'S') {
            return isSafe(account, dialogId) ? "🔒 " + t("msg.noSafeKey") : "🔒 " + t("msg.otherSafe");
        }
        GroupCrypto crypto = crypto(account);
        return crypto != null && crypto.flag("wiped") ? "🔒 " + t("msg.wiped")
                : "🔒 " + (DialogObject.isUserDialog(dialogId) && !message.out && message.fwd_from == null && !isSafe(account, dialogId) ? t("msg.keyLater") : t("msg.noKey"));
    }

    public static String caption(int account, TLRPC.Message message) {
        if (!isOurs(message)) {
            return message.message;
        }
        CharSequence text = show(account, message);
        return text == null ? "" : text.toString();
    }

    static FileCrypto.Info fileInfo(int account, TLRPC.Message message) {
        Opened opened = process(account, MessageObject.getDialogId(message), message);
        return opened == null ? null : opened.file;
    }

    private static long senderOf(int account, TLRPC.Message message) {
        long dialogId = MessageObject.getDialogId(message);
        if (DialogObject.isUserDialog(dialogId)) {
            return message.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
        }
        if (message.from_id instanceof TLRPC.TL_peerUser) {
            return message.from_id.user_id;
        }
        return message.from_id == null && message.out ? UserConfig.getInstance(account).getClientUserId() : 0;
    }

    private static String senderName(int account, TLRPC.Message message) {
        TLRPC.User user = MessagesController.getInstance(account).getUser(senderOf(account, message));
        return user == null ? t("msg.member") : UserObject.getUserName(user);
    }

    private static Opened process(int account, long dialogId, TLRPC.Message message) {
        String text = message.message;
        char type = text.charAt(GroupCrypto.PREFIX.length());
        long from = senderOf(account, message);
        boolean forwarded = message.fwd_from != null || type != 'S' && type != 'X' && isSafe(account, dialogId);
        String key = account + "/" + dialogId + "/" + from + "/" + message.id + "/" + forwarded + "/" + text;
        synchronized (shown) {
            Opened known = shown.get(key);
            if (known != null) {
                return known;
            }
        }
        GroupCrypto crypto = crypto(account);
        if (crypto == null) {
            return new Opened("🔒 " + t("msg.noStore"), null, false);
        }
        if (type == 'P') {
            Opened step = new Opened("", null, false);
            synchronized (shown) {
                shown.put(key, step);
            }
            if (message.fwd_from == null && isSafe(account, dialogId)) {
                queue.postRunnable(() -> Phones.onMessage(account, text));
            }
            return step;
        }
        GroupCrypto.Result result = crypto.receive(dialogId, from, message.id, forwarded, text, now(account), message.edit_hide ? 0 : message.edit_date);
        if (result.edited) {
            String same = account + "/" + dialogId + "/" + from + "/" + message.id + "/";
            synchronized (shown) {
                shown.keySet().removeIf(k -> k.startsWith(same));
            }
        }
        String answer = null;
        FileCrypto.Info file = null;
        boolean ok = false;
        if (type != 'H' && !result.people.isEmpty()) {
            String id = digest(text);
            crypto.setFlag("first/" + id, true);
            if (type == 'D' || type == 'E') {
                crypto.setSecret("joined/" + id, TextUtils.join(",", result.people));
            }
        }
        if (!result.people.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> tellChanged(account, dialogId), 1000);
        }
        switch (result.kind) {
            case TEXT:
                answer = result.text;
                ok = true;
                if (result.file != null) {
                    file = FileCrypto.Info.decode(result.file);
                    ok = file != null;
                    answer = file == null ? "🔒 " + t("msg.unknown") : file.caption;
                }
                break;
            case HELLO:
                if (type == 'A' || (type == 'K' || type == 'L') && DialogObject.isUserDialog(dialogId)) {
                    crypto.setFlag("first/" + digest(text), true);
                }
                break;
            case HELLO_CHANGED:
                crypto.setFlag((type == 'X' ? "dropped/" : "changed/") + digest(text), true);
                AndroidUtilities.runOnUIThread(() -> tellChanged(account, dialogId), 1000);
                break;
            case HELLO_LINKED:
                crypto.setFlag("linked/" + digest(text), true);
                AndroidUtilities.runOnUIThread(() -> tellChanged(account, dialogId), 1000);
                break;
            case DROPPED:
                crypto.setFlag("dropped/" + digest(text), true);
                break;
            case HELLO_BLOCKED:
                crypto.setFlag("blocked/" + digest(text), true);
                break;
            case REJECTED:
                answer = type == 'S' ? "🔒 " + t("msg.damaged") : type == 'M' ? crypto.flag("wiped")
                        ? "🔒 " + t("msg.wiped")
                        : "🔒 " + t("msg.rejected") : "";
                break;
            case NO_KEY:
                if (!forwarded && (crypto.isJoined(dialogId) || dialogId < 0 && isLocked(account, dialogId))) {
                    wait(account, dialogId, from, message);
                }
                return null;
        }
        if (answer == null) {
            answer = "";
        }
        Opened opened = new Opened(answer, file, ok);
        synchronized (shown) {
            shown.put(key, opened);
        }
        if (ok) {
            Backups.touch(account);
        }
        if (type == 'K' || type == 'L') {
            AndroidUtilities.runOnUIThread(() -> retryWaiting(account, dialogId));
        }
        if ("HKAL".indexOf(type) >= 0 && !forwarded && (from == dialogId || dialogId < 0 || result.kind == GroupCrypto.Kind.HELLO_LINKED)) {
            handOut(account, dialogId);
        }
        if (type == 'X' && from == UserConfig.getInstance(account).getClientUserId() ? !crypto.chatsToDrop().isEmpty()
                : result.kind == GroupCrypto.Kind.REJECTED && type != 'M' && !crypto.drops(dialogId).isEmpty()) {
            Phones.work(account);
        }
        return opened;
    }

    public static int lineType(int account, TLRPC.Message message) {
        if (!isOurs(message)) {
            return 0;
        }
        if (Duress.isActive()) {
            return 2;
        }
        char type = message.message.charAt(GroupCrypto.PREFIX.length());
        if (GroupCrypto.isMessage(message.message)) {
            return 0;
        }
        if (type == 'H' || type == 'P') {
            return 1;
        }
        GroupCrypto crypto = crypto(account);
        String id = digest(message.message);
        return crypto != null && (crypto.flag("first/" + id) || crypto.flag("linked/" + id) || crypto.flag("dropped/" + id) || crypto.flag("changed/" + id) || crypto.flag("blocked/" + id)) ? 1 : 2;
    }

    public static String cleanPush(String text) {
        return text == null || !text.contains(GroupCrypto.PREFIX) ? text : IN_PUSH.matcher(text).replaceAll(Duress.isActive() ? org.telegram.messenger.LocaleController.getString(R.string.Message) : "🔒 " + t("msg.encrypted"));
    }

    public static void removeService(Collection<MessageObject> messages) {
        if (messages == null) {
            return;
        }
        for (Iterator<MessageObject> it = messages.iterator(); it.hasNext(); ) {
            MessageObject m = it.next();
            if (m != null && isOurs(m.messageOwner) && !GroupCrypto.isMessage(m.messageOwner.message)) {
                it.remove();
            }
        }
    }

    private static void wait(int account, long dialogId, long from, TLRPC.Message message) {
        String key = account + "/" + dialogId;
        synchronized (waiting) {
            Map<Integer, TLRPC.Message> map = waiting.get(key);
            if (map == null) {
                waiting.put(key, map = new LinkedHashMap<>());
            }
            if (map.size() < 300) {
                map.put(message.id, message);
            }
        }
        GroupCrypto crypto = crypto(account);
        if (crypto == null || !crypto.isJoined(dialogId)) {
            return;
        }
        String person = key + "/" + from;
        Long last = searched.get(person);
        if (message.id <= 0 || last != null && System.currentTimeMillis() - last < 60_000) {
            return;
        }
        searched.put(person, System.currentTimeMillis());
        AndroidUtilities.runOnUIThread(() -> {
            searchHandout(account, dialogId, from, message.id, 9);
            if (message.edit_date > 0) {
                searchHandout(account, dialogId, from, 0, 9);
            }
        });
    }

    private static void searchHandout(int account, long dialogId, long from, int beforeId, int pages) {
        MessagesController controller = MessagesController.getInstance(account);
        TLObject request;
        if (from == 0 || DialogObject.isUserDialog(dialogId)) {
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = controller.getInputPeer(dialogId);
            req.offset_id = beforeId;
            req.limit = 100;
            request = req;
        } else {
            TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
            req.peer = controller.getInputPeer(dialogId);
            req.q = "";
            req.from_id = controller.getInputPeer(from);
            req.flags |= 1;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.offset_id = beforeId;
            req.limit = 100;
            request = req;
        }
        ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> queue.postRunnable(() -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                return;
            }
            ArrayList<TLRPC.Message> messages = ((TLRPC.messages_Messages) response).messages;
            int oldest = beforeId == 0 ? Integer.MAX_VALUE : beforeId;
            for (int i = messages.size() - 1; i >= 0; i--) {
                TLRPC.Message message = messages.get(i);
                oldest = Math.min(oldest, message.id);
                if (isOurs(message) && !GroupCrypto.isMessage(message.message)) {
                    process(account, dialogId, message);
                }
            }
            int next = oldest;
            GroupCrypto crypto = crypto(account);
            boolean theyWait = crypto != null && crypto.isWaiting(dialogId) && !crypto.canHandOut(dialogId);
            AndroidUtilities.runOnUIThread(() -> {
                if ((retryWaiting(account, dialogId) > 0 || theyWait || from == 0) && messages.size() >= 100 && pages > 1) {
                    searchHandout(account, dialogId, from, next, pages - 1);
                }
            });
        }));
    }

    private static int retryWaiting(int account, long dialogId) {
        List<TLRPC.Message> list;
        String key = account + "/" + dialogId;
        synchronized (waiting) {
            Map<Integer, TLRPC.Message> map = waiting.remove(key);
            if (map == null) {
                return 0;
            }
            list = new ArrayList<>(map.values());
        }
        ArrayList<MessageObject> opened = new ArrayList<>();
        for (TLRPC.Message message : list) {
            if (process(account, dialogId, message) != null) {
                opened.add(new MessageObject(account, message, true, true));
            }
        }
        if (!opened.isEmpty()) {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.replaceMessagesObjects, dialogId, opened);
            refreshPreview(account, dialogId);
        }
        return list.size() - opened.size();
    }

    static void refreshPreviews(int account) {
        androidx.collection.LongSparseArray<ArrayList<MessageObject>> all = MessagesController.getInstance(account).dialogMessage;
        for (int i = 0; i < all.size(); i++) {
            remake(account, all.valueAt(i));
        }
        MessagesController.getInstance(account).getSavedMessagesController().remakeMessages();
    }

    static void refreshPreview(int account, long dialogId) {
        remake(account, MessagesController.getInstance(account).dialogMessage.get(dialogId));
        if (isSafe(account, dialogId)) {
            MessagesController.getInstance(account).getSavedMessagesController().remakeMessages();
        }
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
    }

    private static void remake(int account, ArrayList<MessageObject> last) {
        if (last != null) {
            for (MessageObject message : last) {
                if (message != null && isOurs(message.messageOwner)) {
                    message.messageOwner = Media.wrap(account, message.messageOwner);
                    message.updateMessageText();
                    message.contentType = 0;
                    message.setType();
                    message.caption = null;
                    message.generateCaption();
                }
            }
        }
    }

    private static final Set<String> handing = new HashSet<>();

    private static void handOut(int account, long dialogId) {
        queue.postRunnable(() -> {
            GroupCrypto crypto = crypto(account);
            if (crypto == null || !crypto.canHandOut(dialogId) || dialogId < 0 && !isLocked(account, dialogId)) {
                return;
            }
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat storedChat = dialogId > 0 || controller.getChat(-dialogId) != null ? null : org.telegram.messenger.MessagesStorage.getInstance(account).getChatSync(-dialogId);
            TLRPC.User stored = dialogId < 0 || controller.getUser(dialogId) != null ? null : org.telegram.messenger.MessagesStorage.getInstance(account).getUserSync(dialogId);
            String key = UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
            AndroidUtilities.runOnUIThread(() -> {
                if (stored != null) {
                    controller.putUser(stored, true);
                }
                if (storedChat != null) {
                    controller.putChat(storedChat, true);
                }
                if (controller.blockePeers.indexOfKey(dialogId) >= 0 || !handing.add(key)) {
                    return;
                }
                shareKeys(account, dialogId, error -> AndroidUtilities.runOnUIThread(() -> handing.remove(key), error != null && dialogId < 0 ? 60_000 : 0));
            });
        });
    }

    public static void onConnected(int account) {
        if (UserConfig.getInstance(account).getClientUserId() == 0 || touched(account).isEmpty()) {
            return;
        }
        Phones.work(account);
        Phones.onReturn();
        queue.postRunnable(() -> {
            GroupCrypto crypto = crypto(account);
            if (crypto != null) {
                for (long dialogId : crypto.waitingChats()) {
                    handOut(account, dialogId);
                }
                for (long dialogId : crypto.chatsToGreet()) {
                    handOut(account, dialogId);
                }
            }
        });
    }

    private static final Set<String> toldLater = new HashSet<>();

    private static void tellLater(int account, long dialogId) {
        if (!Duress.covered() && toldLater.add(account + "/" + dialogId)) {
            toast(t("send.later"));
            searchHandout(account, dialogId, dialogId, 0, 5);
        }
    }

    public static boolean interceptSend(int account, SendMessagesHelper.SendMessageParams p) {
        if (p.replyQuote != null && p.replyQuote.message != null && isOurs(p.replyQuote.message.messageOwner)) {
            p.replyQuote = null;
        }
        if (!isLocked(account, p.peer)) {
            return false;
        }
        final TLRPC.MessageMedia place = p.location != null || p.retryMessageObject == null || p.retryMessageObject.type != MessageObject.TYPE_GEO ? p.location : p.retryMessageObject.messageOwner.media;
        if (place != null) {
            if (Ask.placeAllowed()) {
                return false;
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (!Ask.place(place instanceof TLRPC.TL_messageMediaGeoLive, () -> SendMessagesHelper.getInstance(account).sendMessage(p))) {
                    refuse();
                }
            });
            return true;
        }
        String old = p.retryMessageObject == null ? null : p.retryMessageObject.messageOwner.message;
        boolean media = p.photo != null || p.document != null;
        if (media ? GroupCrypto.isMessage(p.caption) && Media.isOutgoing(p.path) : GroupCrypto.isMessage(p.message) || GroupCrypto.isMessage(old)) {
            return false;
        }
        boolean ordinary = p.retryMessageObject == null && p.user == null && p.game == null && p.poll == null
                && p.todo == null && p.invoice == null && p.richMessage == null && p.sendingStory == null && p.ttl == 0
                && p.replyToStoryItem == null && p.suggestionParams == null && p.scheduleDate == 0
                && p.quick_reply_shortcut == null && p.quick_reply_shortcut_id == 0;
        boolean text = !TextUtils.isEmpty(p.message) && TextUtils.isEmpty(p.caption) && p.videoEditedInfo == null && p.path == null;
        if (!ordinary || media != TextUtils.isEmpty(p.message) || !media && !text) {
            refuse();
            return true;
        }
        p.replyQuote = null;
        p.effect_id = 0;
        if (!media) {
            encryptAndSend(account, new Outgoing(p, null));
            return true;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (p.videoEditedInfo != null && p.videoEditedInfo.needConvert()) {
                toast(t("send.video"));
            }
            Media.prepare(account, p, (ready, error) -> {
                if (error != null) {
                    notSent(account, p.peer, error, TextUtils.isEmpty(p.caption) ? "" : p.caption);
                } else {
                    encryptAndSend(account, new Outgoing(p, ready));
                }
            });
        });
        return true;
    }

    public static boolean interceptForward(int account, ArrayList<MessageObject> messages, long peer, boolean hideSender, boolean hideCaption,
                                           boolean notify, int scheduleDate, MessageObject topic, long payStars, boolean special) {
        if (!isLocked(account, peer)) {
            if (!isSafe(account, peer)) {
                for (MessageObject m : messages) {
                    if (m != null && m.messageOwner != null && GroupCrypto.isSafe(m.messageOwner.message)) {
                        toast(t("send.fromSafe"));
                        return true;
                    }
                }
            }
            return false;
        }
        if (scheduleDate != 0 || special) {
            refuse();
        } else {
            Reposts.send(account, messages, peer, hideSender, hideCaption, notify, topic, payStars);
        }
        return true;
    }

    static String openedText(int account, TLRPC.Message message) {
        if (!GroupCrypto.isMessage(message.message) || !isLocked(account, MessageObject.getDialogId(message))) {
            return null;
        }
        Opened opened = process(account, MessageObject.getDialogId(message), message);
        if (opened == null || !opened.ok || (opened.file != null) != (message instanceof Media.Shown)) {
            return null;
        }
        return opened.text;
    }

    public static boolean refuseIfLocked(int account, long dialogId) {
        if (!isLocked(account, dialogId)) {
            return false;
        }
        refuse();
        return true;
    }

    public static boolean reactionsOff(MessageObject message) {
        return !Extras.lockedReactions() && behindLock(message);
    }

    public static boolean stillEmoji(MessageObject message) {
        return !Extras.lockedAnimations() && behindLock(message);
    }

    private static boolean behindLock(MessageObject message) {
        return message != null && message.messageOwner != null && (isOurs(message.messageOwner) || isLocked(message.currentAccount, message.getDialogId()));
    }

    public static boolean refuseAi(int account, long dialogId) {
        if (!isLocked(account, dialogId)) {
            return false;
        }
        toast(t("send.noEditor"));
        return true;
    }

    public static boolean encryptedChatOpen() {
        return chatOpen(false);
    }

    public static boolean isPrivate(int account, long dialogId) {
        return org.telegram.messenger.DialogObject.isEncryptedDialog(dialogId) || isLocked(account, dialogId);
    }

    public static boolean privateChatOpen() {
        return chatOpen(true);
    }

    private static boolean chatOpen(boolean secretToo) {
        try {
            final org.telegram.ui.ActionBar.BaseFragment last = org.telegram.ui.LaunchActivity.getLastFragment();
            if (last != null && (last instanceof ChatActivity ? closed(last, secretToo) : closed(last.getParentLayout(), secretToo))) {
                return true;
            }
            final org.telegram.ui.LaunchActivity activity = org.telegram.ui.LaunchActivity.instance;
            return activity != null && org.telegram.messenger.AndroidUtilities.isTablet()
                    && (closed(activity.getRightActionBarLayout(), secretToo) || closed(activity.getActionBarLayout(), secretToo));
        } catch (IndexOutOfBoundsException e) {
            return true;
        }
    }

    private static boolean closed(org.telegram.ui.ActionBar.INavigationLayout layout, boolean secretToo) {
        final List<org.telegram.ui.ActionBar.BaseFragment> stack = layout == null ? null : layout.getFragmentStack();
        for (int i = stack == null ? -1 : stack.size() - 1; i >= 0; i--) {
            if (stack.get(i) instanceof ChatActivity) {
                return closed(stack.get(i), secretToo);
            }
        }
        return false;
    }

    private static boolean closed(org.telegram.ui.ActionBar.BaseFragment chat, boolean secretToo) {
        final long dialogId = ((ChatActivity) chat).getDialogId();
        return secretToo ? isPrivate(chat.getCurrentAccount(), dialogId) : isLocked(chat.getCurrentAccount(), dialogId);
    }

    private static boolean isSealed(TLRPC.InputMedia media) {
        if (media instanceof TLRPC.TL_inputMediaDocument) {
            final String query = ((TLRPC.TL_inputMediaDocument) media).query;
            return query == null || query.isEmpty();
        }
        if (!(media instanceof TLRPC.TL_inputMediaUploadedDocument) || !Media.OUT_TYPE.equals(media.mime_type) || media.thumb != null || media.video_cover != null) {
            return false;
        }
        for (TLRPC.DocumentAttribute attribute : media.attributes) {
            if (!(attribute instanceof TLRPC.TL_documentAttributeFilename) || !Media.OUT_NAME.equals(attribute.file_name)) {
                return false;
            }
        }
        return true;
    }

    public static boolean leaks(int account, org.telegram.tgnet.TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            final TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            return lockedPeer(account, r.peer) && (r.rich_message != null || !GroupCrypto.isOurs(r.message));
        }
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            final TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            return lockedPeer(account, r.peer) && !(isPlace(r.media) ? blank(r.message) : GroupCrypto.isOurs(r.message) && isSealed(r.media));
        }
        if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            final TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            if (!lockedPeer(account, r.peer)) {
                return false;
            }
            for (TLRPC.TL_inputSingleMedia one : r.multi_media) {
                if (!GroupCrypto.isOurs(one.message) || !isSealed(one.media)) {
                    return true;
                }
            }
            return false;
        }
        if (request instanceof TLRPC.TL_messages_editMessage) {
            final TLRPC.TL_messages_editMessage r = (TLRPC.TL_messages_editMessage) request;
            return lockedPeer(account, r.peer) && (r.rich_message != null || !blank(r.message) && !GroupCrypto.isOurs(r.message)
                    || r.media != null && !isPlace(r.media) && !(r.media instanceof TLRPC.TL_inputMediaPoll));
        }
        if (request instanceof TLRPC.TL_messages_saveDraft) {
            final TLRPC.TL_messages_saveDraft r = (TLRPC.TL_messages_saveDraft) request;
            return lockedPeer(account, r.peer) && (r.rich_message != null || r.media != null || !blank(r.message));
        }
        if (request instanceof TLRPC.TL_messages_uploadMedia) {
            final TLRPC.TL_messages_uploadMedia r = (TLRPC.TL_messages_uploadMedia) request;
            return DialogObject.getPeerDialogId(r.peer) != UserConfig.getInstance(account).getClientUserId() && !(r.peer instanceof TLRPC.TL_inputPeerSelf)
                    && lockedPeer(account, r.peer) && !isSealed(r.media);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) {
            final org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage r = (org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) request;
            return lockedPeer(account, r.peer) && (r.rich_message != null || r.media != null && !isSealed(r.media) || !GroupCrypto.isOurs(r.message));
        }
        if (request instanceof TLRPC.TL_messages_initHistoryImport) {
            return lockedPeer(account, ((TLRPC.TL_messages_initHistoryImport) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_uploadImportedMedia) {
            return lockedPeer(account, ((TLRPC.TL_messages_uploadImportedMedia) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_startHistoryImport) {
            return lockedPeer(account, ((TLRPC.TL_messages_startHistoryImport) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_getInlineBotResults) {
            final TLRPC.TL_messages_getInlineBotResults r = (TLRPC.TL_messages_getInlineBotResults) request;
            return !blank(r.query) && !(r.peer instanceof TLRPC.TL_inputPeerSelf) && DialogObject.getPeerDialogId(r.peer) != UserConfig.getInstance(account).getClientUserId()
                    && lockedPeer(account, r.peer);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_account.getWebPagePreview) {
            return encryptedChatOpen();
        }
        if (request instanceof TLRPC.TL_messages_forwardMessages) {
            return lockedPeer(account, ((TLRPC.TL_messages_forwardMessages) request).to_peer);
        }
        if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            return lockedPeer(account, ((TLRPC.TL_messages_sendInlineBotResult) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_sendQuickReplyMessages) {
            return lockedPeer(account, ((TLRPC.TL_messages_sendQuickReplyMessages) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_appendTodoList) {
            return lockedPeer(account, ((TLRPC.TL_messages_appendTodoList) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_addPollAnswer) {
            return lockedPeer(account, ((TLRPC.TL_messages_addPollAnswer) request).peer);
        }
        if (request instanceof TLRPC.TL_messages_search) {
            final TLRPC.TL_messages_search r = (TLRPC.TL_messages_search) request;
            return !blank(r.q) && !r.q.startsWith(GroupCrypto.PREFIX) && lockedPeer(account, r.peer);
        }
        if (request instanceof TLRPC.TL_messages_searchEmojiStickerSets || request instanceof TLRPC.TL_messages_searchCustomEmoji
                || request instanceof TLRPC.TL_messages_searchStickers && ((TLRPC.TL_messages_searchStickers) request).emojis) {
            return encryptedChatOpen();
        }
        return (request instanceof TLRPC.TL_messages_composeMessageWithAI || request instanceof TLRPC.TL_messages_composeRichMessageWithAI
                || request instanceof TLRPC.TL_messages_translateText && !((TLRPC.TL_messages_translateText) request).text.isEmpty()
                || request instanceof TLRPC.TL_messages_translateRichMessage && !((TLRPC.TL_messages_translateRichMessage) request).text.isEmpty())
                && privateChatOpen();
    }

    private static boolean blank(String text) {
        return text == null || text.isEmpty();
    }

    private static boolean isPlace(TLRPC.InputMedia media) {
        return media instanceof TLRPC.TL_inputMediaGeoPoint || media instanceof TLRPC.TL_inputMediaGeoLive || media instanceof TLRPC.TL_inputMediaVenue;
    }

    private static boolean lockedPeer(int account, TLRPC.InputPeer peer) {
        return peer != null && isLocked(account, peer instanceof TLRPC.TL_inputPeerSelf ? UserConfig.getInstance(account).getClientUserId() : DialogObject.getPeerDialogId(peer));
    }

    public static boolean hidesLink(int account, List<Long> dialogs) {
        for (long dialogId : dialogs) {
            if (org.telegram.messenger.DialogObject.isEncryptedDialog(dialogId) || isLocked(account, dialogId)) {
                return true;
            }
        }
        return dialogs.isEmpty() || encryptedChatOpen();
    }

    public static boolean refuseServer() {
        if (!encryptedChatOpen()) {
            return false;
        }
        toast(t("send.noTranslate"));
        return true;
    }

    private static void refuse() {
        toast(t("send.impossible"));
    }

    static void toast(String text) {
        if (Duress.isActive()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show());
    }

    interface Callback {
        void done(String error);
    }

    private static final Map<String, ArrayList<Outgoing>> outbox = new HashMap<>();

    static final class Outgoing {
        final SendMessagesHelper.SendMessageParams p;
        final Media.Ready file;
        TLRPC.Message edit;
        Outgoing(SendMessagesHelper.SendMessageParams p, Media.Ready file) { this.p = p; this.file = file; }
        String text() { return file == null ? p.message : TextUtils.isEmpty(p.caption) ? t("send.file") : t("send.file") + " " + p.caption; }
    }

    static void encryptAndSend(int account, Outgoing item) {
        long dialogId = item.p.peer;
        String key = account + "/" + dialogId;
        AndroidUtilities.runOnUIThread(() -> {
            ArrayList<Outgoing> list = outbox.get(key);
            if (list != null) {
                list.add(item);
                return;
            }
            outbox.put(key, list = new ArrayList<>());
            list.add(item);
            sendNext(account, dialogId);
        });
    }

    private static void sendNext(int account, long dialogId) {
        String key = account + "/" + dialogId;
        ArrayList<Outgoing> list = outbox.get(key);
        if (list == null) {
            return;
        }
        if (list.isEmpty()) {
            outbox.remove(key);
            return;
        }
        Outgoing item = list.get(0);
        SendMessagesHelper.SendMessageParams p = item.p;
        shareKeys(account, dialogId, error -> {
            if (error != null) {
                if (!error.equals(t("key.notJoined")) || !askConnect(BackupHints.screen(true), account, dialogId, true, () -> sendNext(account, dialogId), problem -> dropOutbox(account, dialogId, problem == null ? error : problem))) {
                    dropOutbox(account, dialogId, error);
                }
                return;
            }
            queue.postRunnable(() -> {
                ArrayList<String> parts = new ArrayList<>();
                boolean later = false;
                try {
                    GroupCrypto crypto = crypto(account);
                    String text = p.message;
                    if (item.file != null) {
                        FileCrypto.Info info = item.file.info;
                        text = "";
                        if (info.encode().length > GroupCrypto.MAX_FILE_BYTES) {
                            text = info.caption;
                            info.caption = "";
                        }
                        parts.add(crypto.encryptFile(dialogId, info.encode()));
                    }
                    if (item.edit != null) {
                        parts.add(item.edit instanceof Media.Shown ? crypto.encryptFileEdit(dialogId, item.edit.message, captioned(account, item.edit, text))
                                : crypto.encryptEdit(dialogId, item.edit.message, text));
                        text = "";
                    }
                    for (String part : GroupCrypto.split(text)) {
                        parts.add(crypto.encrypt(dialogId, part));
                    }
                    later = crypto.isWaiting(dialogId);
                } catch (Throwable e) {
                    FileLog.e(e);
                    parts.clear();
                }
                boolean finalLater = later;
                AndroidUtilities.runOnUIThread(() -> {
                    if (isSafe(account, dialogId)) {
                        Backups.onSafeKey(account);
                    }
                    if (finalLater && !parts.isEmpty()) {
                        tellLater(account, dialogId);
                    }
                    list.remove(0);
                    if (parts.isEmpty()) {
                        notSent(account, dialogId, t("send.notEncrypted"), lastText(account, item));
                    }
                    if (item.edit != null && !parts.isEmpty()) {
                        sendEdit(account, item, parts.remove(0));
                    }
                    for (int i = 0; i < parts.size(); i++) {
                        if (i == 0 && item.file != null) {
                            Media.watchSent(account);
                            SendMessagesHelper.SendMessageParams f = SendMessagesHelper.SendMessageParams.of(Media.outgoing(account, item.file.sealed), null,
                                    item.file.sealed.getPath(), dialogId, p.replyToMsg, p.replyToTopMsg, parts.get(0), null, null, null, p.notify, 0, 0, 0, null, null, false);
                            f.payStars = p.payStars;
                            SendMessagesHelper.getInstance(account).sendMessage(f);
                            continue;
                        }
                        SendMessagesHelper.SendMessageParams q = i == 0 ? p : SendMessagesHelper.SendMessageParams.of(parts.get(i), dialogId);
                        q.message = parts.get(i);
                        q.entities = null;
                        q.webPage = null;
                        q.mediaWebPage = null;
                        q.searchLinks = false;
                        q.params = null;
                        q.replyToTopMsg = p.replyToTopMsg;
                        q.notify = p.notify;
                        q.payStars = p.payStars;
                        SendMessagesHelper.getInstance(account).sendMessage(q);
                    }
                    sendNext(account, dialogId);
                });
            });
        });
    }

    private static final Map<String, String> editing = new HashMap<>();

    private static String editKey(int account, Outgoing item) {
        return item.edit == null ? null : account + "/" + item.p.peer + "/" + item.edit.id;
    }

    private static String lastText(int account, Outgoing item) {
        String later = item.edit == null ? null : editing.remove(editKey(account, item));
        return later == null ? item.text() : later;
    }

    public static boolean canEdit(int account, TLRPC.Message message) {
        return editable(account, message) != null;
    }

    public static String editable(int account, TLRPC.Message message) {
        if (Duress.isActive() || !isOurs(message) || !GroupCrypto.isMessage(message.message) || message.fwd_from != null || message.id <= 0) {
            return null;
        }
        long dialogId = MessageObject.getDialogId(message);
        if (!isLocked(account, dialogId) || isSafe(account, dialogId) != GroupCrypto.isSafe(message.message)
                || senderOf(account, message) != UserConfig.getInstance(account).getClientUserId()) {
            return null;
        }
        Opened opened = process(account, dialogId, message);
        if (opened == null || !opened.ok || (opened.file != null) != message instanceof Media.Shown) {
            return null;
        }
        return opened.file == null ? opened.text : opened.file.kind == FileCrypto.Info.ROUND || opened.file.kind == FileCrypto.Info.STICKER ? null : opened.file.caption;
    }

    public static boolean edit(int account, MessageObject message, String text) {
        String before = editable(account, message.messageOwner);
        boolean file = message.messageOwner instanceof Media.Shown;
        if (before == null || !file && TextUtils.isEmpty(text)) {
            refuse();
            return false;
        }
        if (file ? captioned(account, message.messageOwner, text) == null : GroupCrypto.split(text).size() != 1) {
            toast(t("edit.long"));
            return false;
        }
        if (ConnectionsManager.getInstance(account).getConnectionState() == ConnectionsManager.ConnectionStateWaitingForNetwork) {
            toast(t("edit.offline"));
            return false;
        }
        Outgoing item = new Outgoing(SendMessagesHelper.SendMessageParams.of(text, message.getDialogId()), null);
        item.edit = message.messageOwner;
        String key = editKey(account, item);
        if (editing.containsKey(key)) {
            editing.put(key, text);
        } else if (!text.equals(before)) {
            editing.put(key, null);
            encryptAndSend(account, item);
        }
        return true;
    }

    private static byte[] captioned(int account, TLRPC.Message message, String caption) {
        FileCrypto.Info now = fileInfo(account, message), info = now == null ? null : FileCrypto.Info.decode(now.encode());
        if (info == null || caption.length() > GroupCrypto.MAX_FILE_EDIT) {
            return null;
        }
        info.caption = caption;
        if (info.encode().length > GroupCrypto.MAX_FILE_EDIT) {
            info.thumb = new byte[0];
        }
        byte[] bytes = info.encode();
        return bytes.length > GroupCrypto.MAX_FILE_EDIT ? null : bytes;
    }

    private static void sendEdit(int account, Outgoing item, String sealed) {
        TLRPC.TL_messages_editMessage req = new TLRPC.TL_messages_editMessage();
        req.peer = MessagesController.getInstance(account).getInputPeer(item.p.peer);
        req.id = item.edit.id;
        req.message = sealed;
        req.flags |= 2048;
        req.no_webpage = true;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            boolean same = error != null && "MESSAGE_NOT_MODIFIED".equals(error.text);
            if (error == null) {
                MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
            } else if ((error.code == 400 || error.code == 403) && !same) {
                queue.postRunnable(() -> {
                    GroupCrypto crypto = crypto(account);
                    if (crypto != null) {
                        crypto.dropEdit(item.p.peer, sealed);
                    }
                });
            }
            AndroidUtilities.runOnUIThread(() -> {
                String key = editKey(account, item), next = editing.remove(key);
                if (next != null) {
                    Outgoing again = new Outgoing(SendMessagesHelper.SendMessageParams.of(next, item.p.peer), null);
                    again.edit = item.edit;
                    editing.put(key, null);
                    encryptAndSend(account, again);
                } else if (error != null && !same) {
                    notSent(account, item.p.peer, t("edit.failed"), item.text());
                }
            });
        });
    }

    private static void dropOutbox(int account, long dialogId, String error) {
        ArrayList<Outgoing> list = outbox.remove(account + "/" + dialogId);
        if (list == null) {
            return;
        }
        StringBuilder unsent = new StringBuilder();
        for (Outgoing q : list) {
            unsent.append(unsent.length() == 0 ? "" : "\n").append(lastText(account, q));
            if (q.file != null) {
                q.file.sealed.delete();
            }
        }
        notSent(account, dialogId, error, unsent.toString());
    }

    private static void notSent(int account, long dialogId, String error, String text) {
        if (Duress.covered() || Duress.refuses(account, dialogId)) {
            AndroidUtilities.runOnUIThread(() -> notSent(account, dialogId, error, text), 3000);
            return;
        }
        org.telegram.ui.ActionBar.BaseFragment fragment = org.telegram.ui.LaunchActivity.getLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            toast(t("send.failedWhy", error));
            return;
        }
        new AlertDialog.Builder(fragment.getParentActivity())
                .setTitle(t("send.failed"))
                .setMessage(error + "\n\n" + t("send.yourText") + "\n" + text)
                .setPositiveButton(t("send.copy"), (d, w) -> AndroidUtilities.addToClipboard(text))
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Close), null)
                .setOnDismissListener(d -> {
                    if (Duress.isActive()) {
                        notSent(account, dialogId, error, text);
                    }
                })
                .show();
    }

    private static void shareKeys(int account, long dialogId, Callback callback) {
        if (isSafe(account, dialogId)) {
            callback.done(crypto(account) == null ? t("msg.noStore") : null);
            return;
        }
        TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(-dialogId);
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        long me = UserConfig.getInstance(account).getClientUserId();
        long sendAs = chat == null ? 0 : ChatObject.getSendAsPeerId(chat, full, true);
        if (!available(account, dialogId)) {
            callback.done(DialogObject.isUserDialog(dialogId) ? t("key.notUser") : t("key.notGroup"));
            return;
        }
        if (chat != null && (ChatObject.shouldSendAnonymously(chat) || sendAs != 0 && sendAs != me && full != null && full.default_send_as != null)) {
            callback.done(t("key.asChannel"));
            return;
        }
        int autoDelete = autoDelete(account, dialogId);
        loadMembers(account, dialogId, (ids, error) -> {
            if (error != null) {
                callback.done(error);
                return;
            }
            queue.postRunnable(() -> {
                String problem = null;
                List<GroupCrypto.Outgoing> messages = null;
                try {
                    GroupCrypto crypto = crypto(account);
                    if (crypto == null) {
                        problem = t("msg.noStore");
                    } else if (!crypto.isJoined(dialogId)) {
                        problem = t("key.notJoined");
                    } else {
                        boolean quiet = crypto.changedKeys(dialogId).isEmpty();
                        messages = crypto.prepare(dialogId, ids, now(account), autoDelete);
                        if (quiet && !crypto.changedKeys(dialogId).isEmpty()) {
                            AndroidUtilities.runOnUIThread(() -> tellChanged(account, dialogId), 1000);
                        }
                    }
                } catch (GroupCrypto.NobodyException e) {
                    problem = DialogObject.isUserDialog(dialogId) ? t("key.otherNotJoined")
                            : t("key.nobody");
                } catch (Throwable e) {
                    FileLog.e(e);
                    problem = t("key.prepare");
                }
                String finalProblem = problem;
                List<GroupCrypto.Outgoing> finalMessages = messages;
                AndroidUtilities.runOnUIThread(() -> {
                    if (finalProblem != null) {
                        callback.done(finalProblem);
                    } else {
                        deliver(account, dialogId, finalMessages, 0, callback);
                    }
                });
            });
        });
    }

    private static int autoDelete(int account, long dialogId) {
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Dialog dialog = controller.dialogs_dict.get(dialogId);
        TLRPC.UserFull user = dialogId > 0 ? controller.getUserFull(dialogId) : null;
        TLRPC.ChatFull chat = dialogId < 0 ? controller.getChatFull(-dialogId) : null;
        return Math.max(dialog == null ? 0 : dialog.ttl_period, user != null ? user.ttl_period : chat != null ? chat.ttl_period : 0);
    }

    private static void deliver(int account, long dialogId, List<GroupCrypto.Outgoing> messages, int index, Callback callback) {
        if (index >= messages.size()) {
            callback.done(null);
            return;
        }
        GroupCrypto.Outgoing message = messages.get(index);
        sendService(account, dialogId, message.text, error -> {
            if (error != null) {
                callback.done(error);
                return;
            }
            queue.postRunnable(() -> {
                crypto(account).delivered(dialogId, message);
                AndroidUtilities.runOnUIThread(() -> deliver(account, dialogId, messages, index + 1, callback));
            });
        });
    }

    static void sendService(int account, long dialogId, String text, Callback callback) {
        TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.message = text;
        req.silent = true;
        req.no_webpage = true;
        do {
            req.random_id = Utilities.random.nextLong();
        } while (req.random_id == 0);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (response instanceof TLRPC.Updates) {
                TLRPC.Updates updates = (TLRPC.Updates) response;
                if (updates instanceof TLRPC.TL_updateShortSentMessage) {
                    MessagesController.getInstance(account).processUpdates(whole(account, dialogId, text, (TLRPC.TL_updateShortSentMessage) updates), false);
                } else {
                    MessagesController.getInstance(account).processUpdates(updates, false);
                }
            }
            String problem = null;
            if (error != null) {
                String code = error.text == null ? "" : error.text;
                problem = code.startsWith("FLOOD_WAIT") || code.startsWith("SLOWMODE_WAIT")
                        ? t("key.wait", code.replaceAll("\\D", ""))
                        : t("key.send", code);
            }
            String finalProblem = problem;
            AndroidUtilities.runOnUIThread(() -> callback.done(finalProblem));
        });
    }

    private static TLRPC.Updates whole(int account, long dialogId, String text, TLRPC.TL_updateShortSentMessage sent) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = sent.id;
        message.out = true;
        message.silent = true;
        message.flags = 2 | 256 | 8192;
        message.peer_id = MessagesController.getInstance(account).getPeer(dialogId);
        message.from_id = new TLRPC.TL_peerUser();
        message.from_id.user_id = UserConfig.getInstance(account).getClientUserId();
        message.dialog_id = dialogId;
        message.date = sent.date;
        message.message = text;
        message.media = new TLRPC.TL_messageMediaEmpty();
        if (sent.ttl_period != 0) {
            message.ttl_period = sent.ttl_period;
            message.flags |= 33554432;
        }
        TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
        update.message = message;
        update.pts = sent.pts;
        update.pts_count = sent.pts_count;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = sent.date;
        return updates;
    }

    private interface MembersCallback {
        void done(Set<Long> ids, String error);
    }

    private static void loadMembers(int account, long dialogId, MembersCallback callback) {
        if (DialogObject.isUserDialog(dialogId)) {
            Set<Long> two = new HashSet<>();
            two.add(UserConfig.getInstance(account).getClientUserId());
            two.add(dialogId);
            callback.done(two, null);
            return;
        }
        String key = account + "/" + dialogId;
        Members cached = membersCache.get(key);
        if (cached != null && System.currentTimeMillis() - cached.time < 20_000 && System.currentTimeMillis() >= cached.time) {
            callback.done(cached.ids, null);
            return;
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = controller.getChat(-dialogId);
        if (chat == null) {
            callback.done(null, t("key.noGroup"));
            return;
        }
        if (chat.participants_count > MAX_MEMBERS) {
            callback.done(null, t("key.tooMany", MAX_MEMBERS));
            return;
        }
        if (ChatObject.isChannel(chat)) {
            loadPage(account, dialogId, new HashSet<>(), 0, callback);
            return;
        }
        TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
        req.chat_id = -dialogId;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            Set<Long> ids = new HashSet<>();
            if (response instanceof TLRPC.TL_messages_chatFull) {
                TLRPC.TL_messages_chatFull res = (TLRPC.TL_messages_chatFull) response;
                controller.putUsers(res.users, false);
                if (res.full_chat != null && res.full_chat.participants != null) {
                    for (TLRPC.ChatParticipant participant : res.full_chat.participants.participants) {
                        ids.add(participant.user_id);
                    }
                }
            }
            finishMembers(key, ids, callback);
        }));
    }

    private static void loadPage(int account, long dialogId, Set<Long> ids, int offset, MembersCallback callback) {
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
        req.channel = controller.getInputChannel(-dialogId);
        req.filter = new TLRPC.TL_channelParticipantsRecent();
        req.offset = offset;
        req.limit = 200;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.TL_channels_channelParticipants)) {
                callback.done(null, t("key.hiddenList"));
                return;
            }
            TLRPC.TL_channels_channelParticipants res = (TLRPC.TL_channels_channelParticipants) response;
            controller.putUsers(res.users, false);
            for (TLRPC.ChannelParticipant participant : res.participants) {
                long id = MessageObject.getPeerId(participant.peer);
                if (id == 0) {
                    id = participant.user_id;
                }
                if (id > 0 && !(participant instanceof TLRPC.TL_channelParticipantBanned) && !(participant instanceof TLRPC.TL_channelParticipantLeft)) {
                    ids.add(id);
                }
            }
            int next = offset + res.participants.size();
            if (!res.participants.isEmpty() && next < res.count && next < 1000) {
                loadPage(account, dialogId, ids, next, callback);
            } else {
                finishMembers(account + "/" + dialogId, ids, callback);
            }
        }));
    }

    private static void finishMembers(String key, Set<Long> ids, MembersCallback callback) {
        if (ids.isEmpty()) {
            callback.done(null, t("key.noList"));
            return;
        }
        if (ids.size() > MAX_MEMBERS) {
            callback.done(null, t("key.tooMany", MAX_MEMBERS));
            return;
        }
        Members members = new Members();
        members.time = System.currentTimeMillis();
        members.ids = ids;
        membersCache.put(key, members);
        callback.done(ids, null);
    }

    public static int lockIcon(int account, long dialogId) {
        return isLocked(account, dialogId) ? R.drawable.cryptogram_locked : R.drawable.wallet_comment_unlocked;
    }

    public static boolean isBotChat(int account, long dialogId) {
        return DialogObject.isUserDialog(dialogId) && !UserObject.isReplyUser(dialogId) && !UserObject.isService(dialogId)
                && dialogId != UserObject.VERIFY && dialogId != UserObject.OAUTH && UserObject.isBot(MessagesController.getInstance(account).getUser(dialogId));
    }

    public static boolean warnsOpenChat(int account, long dialogId) {
        return !Duress.isActive() && (isBotChat(account, dialogId) || available(account, dialogId) && !isLocked(account, dialogId));
    }

    public static android.view.View openChatWarning(ChatActivity chat) {
        final boolean bot = isBotChat(chat.getCurrentAccount(), chat.getDialogId());
        android.widget.TextView view = new android.widget.TextView(chat.getContext());
        int red = chat.getThemedColor(org.telegram.ui.ActionBar.Theme.key_text_RedRegular);
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder("!  " + (bot ? t("lock.bot") : Ask.isOpen(chat) ? t("lock.public") : t("lock.warning")));
        android.graphics.drawable.Drawable icon = chat.getContext().getResources().getDrawable(R.drawable.msg_warning).mutate();
        icon.setColorFilter(new android.graphics.PorterDuffColorFilter(red, android.graphics.PorterDuff.Mode.SRC_IN));
        icon.setBounds(0, 0, AndroidUtilities.dp(17), AndroidUtilities.dp(17));
        text.setSpan(new org.telegram.ui.Components.ColoredImageSpan(icon, org.telegram.ui.Components.ColoredImageSpan.ALIGN_CENTER) {{ setOverrideColor(red); }}, 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        view.setText(text);
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13);
        view.setTextColor(chat.getThemedColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteGrayText));
        view.setGravity(android.view.Gravity.CENTER);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        android.widget.ImageView info = new android.widget.ImageView(chat.getContext()) {
            private float downX, downY;
            private boolean calm;

            @Override
            public boolean onTouchEvent(android.view.MotionEvent event) {
                if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    calm = chat.getChatListView() == null || chat.getChatListView().getScrollState() == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE;
                } else if (Math.hypot(event.getX() - downX, event.getY() - downY) > AndroidUtilities.dp(8)) {
                    calm = false;
                }
                if (!calm) {
                    setPressed(false);
                    return true;
                }
                return super.onTouchEvent(event);
            }
        };
        info.setImageResource(R.drawable.msg_info);
        info.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        info.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(5), AndroidUtilities.dp(10), AndroidUtilities.dp(5));
        info.setColorFilter(new android.graphics.PorterDuffColorFilter(chat.getThemedColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteBlueText), android.graphics.PorterDuff.Mode.SRC_IN));
        info.setContentDescription(t("memo.title"));
        info.setOnClickListener(v -> chat.presentFragment(new Memo(bot, !bot && Ask.isOpen(chat))));

        android.widget.LinearLayout line = new android.widget.LinearLayout(chat.getContext());
        view.setPadding(AndroidUtilities.dp(12), 0, 0, 0);
        line.addView(view, new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1));
        line.addView(info, new android.widget.LinearLayout.LayoutParams(AndroidUtilities.dp(44), android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        return line;
    }

    public static void onLockClick(ChatActivity chat) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (chat.getParentActivity() == null) {
            return;
        }
        GroupCrypto crypto = crypto(account);
        if (isSafe(account, dialogId)) {
            onSafeClick(chat, crypto);
            return;
        }
        boolean personal = DialogObject.isUserDialog(dialogId);
        if (isLocked(account, dialogId) && crypto != null && !connected(crypto, dialogId) && available(account, dialogId)) {
            askConnect(chat, account, dialogId, false, () -> tellChanged(account, dialogId), problem -> {});
            return;
        }
        if (isLocked(account, dialogId)) {
            chat.showDialog(new AlertDialog.Builder(chat.getParentActivity())
                    .setTitle(t("lock.openTitle"))
                    .setMessage(t("lock.openText"))
                    .setPositiveButton(t("lock.open"), (d, w) -> {
                        chat.saveDraft();
                        setLocked(account, dialogId, false);
                        reopen(chat);
                    })
                    .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                    .setNeutralButton(personal ? t("lock.compare") : t("lock.members"), (d, w) -> showMembers(chat))
                    .create());
            return;
        }
        if (crypto == null) {
            toast(t("msg.noStore"));
            return;
        }
        if (connected(crypto, dialogId)) {
            setLocked(account, dialogId, true);
            Reveal.prepare(dialogId);
            reopen(chat);
            BackupHints.onLocked();
            return;
        }
        chat.showDialog(new AlertDialog.Builder(chat.getParentActivity())
                .setTitle(t("lock.onTitle"))
                .setMessage((personal ? t("lock.personalText") + "\n\n"
                        : t("lock.groupText") + "\n\n⚠️ " + t("lock.limit", MAX_MEMBERS) + "\n\n")
                        + t("lock.onText") + "\n\n" + t("lock.vault", t("vault.title")))
                .setPositiveButton(t("lock.on"), (d, w) -> {
                    Runnable go = () -> connect(account, dialogId, problem -> {
                        if (problem != null) {
                            toast(problem);
                            return;
                        }
                        setLocked(account, dialogId, true);
                        Reveal.prepare(dialogId);
                        reopen(chat);
                        BackupHints.onLocked();
                    });
                    if (crypto.mustAsk(dialogId)) {
                        Phones.choose(chat, account, go, () -> {});
                    } else {
                        go.run();
                    }
                })
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private static boolean connected(GroupCrypto crypto, long dialogId) {
        return crypto.isJoined(dialogId) && !crypto.flag("unsent/" + dialogId);
    }

    public static int lockColor(int account, long dialogId) {
        GroupCrypto crypto = crypto(account);
        return crypto == null || isSafe(account, dialogId) || connected(crypto, dialogId)
                ? org.telegram.ui.ActionBar.Theme.key_avatar_nameInMessageGreen : org.telegram.ui.ActionBar.Theme.key_avatar_nameInMessageOrange;
    }

    private static void paintLock(int account, long dialogId) {
        org.telegram.ui.ActionBar.BaseFragment fragment = org.telegram.ui.LaunchActivity.getSafeLastFragment();
        if (fragment instanceof ChatActivity && fragment.getCurrentAccount() == account && ((ChatActivity) fragment).getDialogId() == dialogId && !Duress.isActive()) {
            ((ChatActivity) fragment).cryptogramPaintLock();
        }
    }

    private static final ConcurrentHashMap<String, Object> connecting = new ConcurrentHashMap<>();
    private static final Map<String, Object> lastAttempt = new HashMap<>();
    private static final Set<String> askedConnect = new HashSet<>();

    static void connect(int account, long dialogId, Callback callback) {
        String key = UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
        if (connecting.containsKey(key)) {
            callback.done(t("lock.busy"));
            return;
        }
        Object attempt = new Object();
        connecting.put(key, attempt);
        lastAttempt.put(key, attempt);
        AndroidUtilities.runOnUIThread(() -> connecting.remove(key, attempt), 60_000);
        loadMembers(account, dialogId, (ids, error) -> {
            GroupCrypto crypto = crypto(account);
            String hello = null, problem = error;
            if (problem == null && crypto == null) {
                problem = t("msg.noStore");
            }
            if (problem == null) {
                try {
                    crypto.setFlag("unsent/" + dialogId, true);
                    hello = crypto.join(dialogId, now(account));
                } catch (Throwable e) {
                    FileLog.e(e);
                    problem = t("key.prepare");
                }
            }
            if (problem != null) {
                connecting.remove(key, attempt);
                callback.done(problem);
                return;
            }
            final String sent = hello;
            sendService(account, dialogId, hello, failure -> {
                connecting.remove(key, attempt);
                if (failure != null) {
                    if (lastAttempt.get(key) == attempt) {
                        crypto.leave(dialogId);
                        crypto.setFlag("unsent/" + dialogId, false);
                    }
                    callback.done(failure);
                    return;
                }
                crypto.announced(dialogId, sent);
                crypto.setFlag("unsent/" + dialogId, false);
                askedConnect.remove(key);
                paintLock(account, dialogId);
                searchHandout(account, dialogId, 0, 0, 3);
                if (!crypto.isMain() && dialogId < 0) {
                    searchHandout(account, dialogId, UserConfig.getInstance(account).getClientUserId(), 0, 3);
                }
                callback.done(null);
            });
        });
    }

    private static boolean askConnect(org.telegram.ui.ActionBar.BaseFragment screen, int account, long dialogId, boolean sending, Runnable done, Callback cancelled) {
        GroupCrypto crypto = crypto(account);
        if (screen == null || crypto == null || screen.getCurrentAccount() != account || ((ChatActivity) screen).getDialogId() != dialogId
                || !isLocked(account, dialogId) || !available(account, dialogId)) {
            return false;
        }
        Runnable go = () -> connect(account, dialogId, problem -> {
            paintLock(account, dialogId);
            if (problem != null) {
                if (!sending) {
                    toast(problem);
                }
                cancelled.done(problem);
                return;
            }
            toast(t("chat.lockOn"));
            done.run();
        });
        if (crypto.chatsToJoin().contains(dialogId) || !crypto.isMain() && !crypto.replaced(dialogId)) {
            go.run();
            return true;
        }
        boolean[] chosen = new boolean[1];
        return screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(t("lock.phoneTitle"))
                .setMessage(t(crypto.replaced(dialogId) ? "lock.replaced" : "lock.newHere") + "\n\n" + t("lock.phoneText"))
                .setPositiveButton(t(sending ? "lock.connectSend" : "lock.connect"), (d, w) -> {
                    chosen[0] = true;
                    if (crypto.mustAsk(dialogId)) {
                        Phones.choose(screen, account, go, () -> cancelled.done(null));
                    } else {
                        go.run();
                    }
                })
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                .setNeutralButton(sending ? null : t("lock.openLock"), (d, w) -> {
                    ((ChatActivity) screen).saveDraft();
                    setLocked(account, dialogId, false);
                    reopen((ChatActivity) screen);
                })
                .create(), d -> {
                    if (!chosen[0]) {
                        cancelled.done(null);
                    }
                }) != null;
    }

    private static void onSafeClick(ChatActivity chat, GroupCrypto crypto) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        if (isLocked(account, dialogId)) {
            chat.showDialog(new AlertDialog.Builder(chat.getParentActivity())
                    .setTitle(t("lock.openTitle"))
                    .setMessage(t("safe.openText"))
                    .setPositiveButton(t("lock.open"), (d, w) -> {
                        chat.saveDraft();
                        setLocked(account, dialogId, false);
                        reopen(chat);
                    })
                    .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                    .create());
            return;
        }
        if (crypto == null) {
            toast(t("msg.noStore"));
            return;
        }
        Runnable close = () -> {
            try {
                crypto.safeKey();
            } catch (Throwable e) {
                FileLog.e(e);
                toast(t("safe.noKey"));
                return;
            }
            setLocked(account, dialogId, true);
            Backups.onSafeKey(account);
            Reveal.prepare(dialogId);
            reopen(chat);
            BackupHints.onLocked();
        };
        boolean copied = Backups.secret(account) != null;
        if (crypto.hasSafe() && copied) {
            close.run();
            return;
        }
        chat.showDialog(new AlertDialog.Builder(chat.getParentActivity())
                .setTitle(t("safe.title"))
                .setMessage(t("safe.text") + "\n\n"
                        + (copied ? t("safe.copied")
                        + (Backups.isAuto(account) && Backups.phoneAvailable() ? "" : "\n\n⚠️ " + t("safe.noDaily"))
                        : "⚠️ " + t("safe.noCopy")))
                .setPositiveButton(t("lock.on"), (d, w) -> close.run())
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                .setNeutralButton(copied ? null : t("safe.copyFirst"), (d, w) -> chat.presentFragment(new BackupActivity()))
                .create());
    }

    static void reopen(ChatActivity chat) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        refreshPreview(account, dialogId);
        if (chat.getParentLayout() == null || chat.getParentLayout().getLastFragment() != chat) {
            return;
        }
        Bundle args = new Bundle();
        if (DialogObject.isUserDialog(dialogId)) {
            args.putLong("user_id", dialogId);
        } else {
            args.putLong("chat_id", -dialogId);
        }
        chat.presentFragment(new ChatActivity(args), true);
    }

    private static void showMembers(ChatActivity chat) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        loadMembers(account, dialogId, (ids, error) -> {
            if (Duress.covered()) {
                return;
            }
            GroupCrypto crypto = crypto(account);
            if (error != null || crypto == null || chat.getParentActivity() == null) {
                toast(error != null ? error : t("msg.noStore"));
                return;
            }
            List<GroupCrypto.Member> members = crypto.members(dialogId, ids);
            if (DialogObject.isUserDialog(dialogId)) {
                if (members.isEmpty()) {
                    toast(t("lock.nothing"));
                } else {
                    showCode(chat, members.get(0));
                }
                return;
            }
            CharSequence[] items = new CharSequence[members.size()];
            for (int i = 0; i < items.length; i++) {
                GroupCrypto.Member m = members.get(i);
                items[i] = (m.blocked ? "⛔ " : m.verified ? "✅ " : "") + name(account, m.userId)
                        + (m.phones > 1 ? " 📱" + m.phones : "") + (m.blocked ? " — " + t("lock.keyChanged") : m.relayedBy != 0 ? " — " + t("lock.keyRelayed", name(account, m.relayedBy)) : "");
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(chat.getParentActivity())
                    .setTitle(t("lock.joined", members.size() + 1, ids.size()))
                    .setItems(items, (d, which) -> showCode(chat, members.get(which)))
                    .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Close), null);
            if (items.length == 0) {
                builder.setMessage(t("lock.onlyYou"));
            }
            chat.showDialog(builder.create());
        });
    }

    public static void onChatOpened(ChatActivity chat) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        Phones.show();
        if (!Duress.isActive() && !isSafe(account, dialogId) && isLocked(account, dialogId)) {
            AndroidUtilities.runOnUIThread(() -> tellChanged(account, dialogId), 1000);
        }
    }

    private static void tellChanged(int account, long dialogId) {
        if (isSafe(account, dialogId)) {
            return;
        }
        queue.postRunnable(() -> {
            GroupCrypto crypto = crypto(account);
            boolean away = crypto != null && !connected(crypto, dialogId);
            AndroidUtilities.runOnUIThread(() -> paintLock(account, dialogId));
            if (away) {
                AndroidUtilities.runOnUIThread(() -> {
                    String key = UserConfig.getInstance(account).getClientUserId() + "/" + dialogId;
                    if (!connecting.containsKey(key) && !connected(crypto, dialogId) && !askedConnect.contains(key) && askConnect(BackupHints.screen(true), account, dialogId, false, () -> tellChanged(account, dialogId), problem -> {})) {
                        askedConnect.add(key);
                    }
                });
                return;
            }
            Map<Long, String> changed = crypto == null ? new HashMap<>() : crypto.changedKeys(dialogId);
            if (changed.isEmpty()) {
                return;
            }
            Set<Integer> kinds = new HashSet<>();
            for (String notice : changed.values()) {
                kinds.add(GroupCrypto.noticeKind(notice));
            }
            int kind = kinds.contains(GroupCrypto.NEW_KEY) ? GroupCrypto.NEW_KEY : kinds.contains((int) GroupCrypto.NEW_PERSON) ? GroupCrypto.NEW_PERSON : GroupCrypto.NEW_PHONE;
            changed.values().removeIf(notice -> GroupCrypto.noticeKind(notice) != kind);
            String title = t(kind == GroupCrypto.NEW_KEY ? "key.newTitle" : kind == GroupCrypto.NEW_PERSON ? "key.personTitle" : "key.phoneTitle");
            String words = kind == GroupCrypto.NEW_KEY ? "key.newText" : kind == GroupCrypto.NEW_PERSON ? "key.personText" : "key.phoneText";
            List<Long> users = new ArrayList<>(changed.keySet());
            AndroidUtilities.runOnUIThread(() -> {
                org.telegram.ui.ActionBar.BaseFragment screen = BackupHints.screen(true);
                if (screen == null || screen.getCurrentAccount() != account || ((ChatActivity) screen).getDialogId() != dialogId || !isLocked(account, dialogId)) {
                    return;
                }
                StringBuilder names = new StringBuilder();
                int most = kind == GroupCrypto.NEW_PERSON ? users.size() : 5;
                for (int i = 0; i < Math.min(most, users.size()); i++) {
                    names.append(i == 0 ? "" : ", ").append(name(account, users.get(i)));
                }
                screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                        .setTitle(title)
                        .setMessage(t(words, names + (users.size() > most ? "…" : "")))
                        .setPositiveButton(org.telegram.messenger.LocaleController.getString(R.string.OK), (d, w) -> queue.postRunnable(() -> {
                            crypto.seenChanged(dialogId, changed);
                            handOut(account, dialogId);
                            tellChanged(account, dialogId);
                        }))
                        .setNeutralButton(t("lock.compare"), (d, w) -> showMembers((ChatActivity) screen))
                        .create());
            });
        });
    }

    private static String names(int account, String users) {
        String[] ids = users.split(",");
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(5, ids.length); i++) {
            names.append(i == 0 ? "" : ", ").append(name(account, Long.parseLong(ids[i])));
        }
        return names + (ids.length > 5 ? "…" : "");
    }

    private static String name(int account, long userId) {
        TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
        return user == null ? t("msg.memberId", userId) : UserObject.getUserName(user);
    }

    static String pretty(String code) {
        StringBuilder pretty = new StringBuilder();
        for (int i = 0; i < code.length(); i += 5) {
            pretty.append(code, i, Math.min(code.length(), i + 5)).append(i % 20 == 15 ? "\n" : "  ");
        }
        return pretty.toString().trim();
    }

    private static void showCode(ChatActivity chat, GroupCrypto.Member member) {
        int account = chat.getCurrentAccount();
        long dialogId = chat.getDialogId();
        GroupCrypto crypto = crypto(account);
        String code = crypto == null ? null : crypto.safetyNumber(dialogId, member.userId);
        if (code == null || chat.getParentActivity() == null) {
            return;
        }
        chat.showDialog(new AlertDialog.Builder(chat.getParentActivity())
                .setTitle(name(account, member.userId))
                .setMessage((member.blocked ? t("lock.changedText") + "\n\n" : "")
                        + pretty(code)
                        + "\n\n" + t("lock.compareText"))
                .setPositiveButton(t("lock.match"), (d, w) -> {
                    crypto.verify(dialogId, member.userId, code);
                    handOut(account, dialogId);
                    toast(t("lock.confirmed"));
                    if (member.blocked) {
                        synchronized (shown) {
                            shown.clear();
                        }
                        searched.clear();
                        reopen(chat);
                    }
                })
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Close), null)
                .create());
    }
}
