package org.cryptogram;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Backups on the phone (Downloads/Backup), in "Saved Messages" or in any file, and cleaning of this phone.
 *
 * A series: files with the same 8 letters in the name come from one phone, each newer one contains all of the older ones.
 * Only within a series may old files be removed. After the texts were wiped (or restored) a new series begins, so the file
 * with the wiped texts is never replaced by a poorer one.
 */
final class Backups {

    private static final Pattern NAME = Pattern.compile("(?:backup|cryptogram-copy)-([0-9a-f]{8})-[0-9]{8}-[0-9]{6}\\.bin");
    private static final long DAY = 24 * 3600_000L;
    private static final long MAX_BYTES = 500L * 1024 * 1024;
    private static final int KEEP = 2;
    /** length of "yyyyMMdd-HHmmss.bin" at the end of the name */
    private static final int DATE = 19;

    private static final DispatchQueue queue = new DispatchQueue("cryptogramBackup");
    private static final Map<String, Pending> pending = new HashMap<>();
    private static final Set<Integer> watched = new HashSet<>();
    /** account - since when; after an hour without an answer another attempt is allowed */
    private static final Map<Integer, Long> sending = new ConcurrentHashMap<>();
    private static final Set<Integer> scheduled = ConcurrentHashMap.newKeySet();

    private Backups() {}

    interface Done<T> {
        /** On the main thread; error is null on success. */
        void done(T result, String error);
    }

    interface Opener {
        InputStream open() throws Exception;
    }

    static final class Copy {
        File file;
        long size;
        Set<String> texts = new HashSet<>();
    }

    static final class Restored {
        int files, added, otherCode, failed;
        /** which secret the closed files ask for */
        boolean needPassword, needCode;
        long time;
    }

    private static final class Pending {
        Copy copy;
        boolean wipe;
        Done<Copy> callback;
    }

    // ---- settings ----

    private static SharedPreferences prefs() {
        return Groups.prefs();
    }

    private static long user(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    private static String saved(GroupCrypto crypto, String name) {
        String value = crypto == null ? null : crypto.secret(name);
        return value == null || value.isEmpty() ? null : value;
    }

    /** What new copies are locked with; null if backups are off. */
    static Backup.Secret secret(int account) {
        return secret(Groups.crypto(account));
    }

    private static Backup.Secret secret(GroupCrypto crypto) {
        Backup.Secret password = Backup.Secret.load(saved(crypto, "backup_key"));
        if (password != null) {
            return password;
        }
        String code = saved(crypto, "backup_code");
        return code == null ? null : Backup.Secret.ofCode(code);
    }

    /** Older copies of this phone may still be locked with the previous password or with the code. */
    private static List<Backup.Secret> known(GroupCrypto crypto) {
        List<Backup.Secret> list = new ArrayList<>();
        for (String name : new String[]{"backup_key", "backup_oldkey"}) {
            Backup.Secret password = Backup.Secret.load(saved(crypto, name));
            if (password != null) {
                list.add(password);
            }
        }
        String code = saved(crypto, "backup_code");
        if (code != null) {
            list.add(Backup.Secret.ofCode(code));
        }
        return list;
    }

    static Backup.Keyring keyring(int account, String typedCode, String typedPassword) {
        return new Backup.Keyring(known(Groups.crypto(account)), typedCode, typedPassword);
    }

    /** One password (or paper) is enough for all accounts of this phone. */
    static Backup.Secret secretOfOtherAccount(int account) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a != account && UserConfig.getInstance(a).isClientActivated()) {
                Backup.Secret secret = secret(a);
                if (secret != null) {
                    return secret;
                }
            }
        }
        return null;
    }

    static void setSecret(int account, Backup.Secret secret) {
        GroupCrypto crypto = Groups.crypto(account);
        boolean first = secret(crypto) == null;
        // first the new series: copies locked in the old way are not replaced by new ones
        newSeries(crypto);
        String old = saved(crypto, "backup_key");
        if (old != null) {
            crypto.setSecret("backup_oldkey", old);
        }
        if (secret.isPassword()) {
            crypto.setSecret("backup_key", secret.save());
        } else {
            crypto.setSecret("backup_code", secret.code);
            crypto.setSecret("backup_key", "");
        }
        if (first) {
            setAuto(account, true);
        }
    }

    /** Argon2 takes a second or two, so not on the main thread. */
    static void makePassword(String password, Done<Backup.Secret> callback) {
        queue.postRunnable(() -> {
            Backup.Secret secret = null;
            try {
                secret = Backup.Secret.ofPassword(password);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            Backup.Secret result = secret;
            AndroidUtilities.runOnUIThread(() -> callback.done(result, result == null ? "На телефоне не хватило памяти. Закройте другие приложения и попробуйте снова." : null));
        });
    }

    static void checkPassword(Backup.Secret secret, String password, Done<Boolean> callback) {
        queue.postRunnable(() -> {
            Boolean ok = null;
            try {
                ok = secret.matches(password);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            Boolean result = ok;
            AndroidUtilities.runOnUIThread(() -> callback.done(result, result == null ? "На телефоне не хватило памяти. Закройте другие приложения и попробуйте снова." : null));
        });
    }

    private static void newSeries(GroupCrypto crypto) {
        crypto.setSecret("backup_series", String.format(Locale.US, "%08x", new java.security.SecureRandom().nextInt()));
    }

    static boolean isAuto(int account) {
        return prefs().getBoolean("backup_auto_" + user(account), false);
    }

    static void setAuto(int account, boolean value) {
        prefs().edit().putBoolean("backup_auto_" + user(account), value).apply();
    }

    static final int PHONE = 1, SAVED = 2, BOTH = 3;

    /** Before Android 10 a file cannot be put into Downloads without a permission for all files. */
    static boolean phoneAvailable() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static int where(int account) {
        return phoneAvailable() ? prefs().getInt("backup_where_" + user(account), PHONE) : SAVED;
    }

    static void setWhere(int account, int value) {
        if (value != where(account)) {
            // the new place has no copy yet: do not wait for a new message or for tomorrow
            prefs().edit().putInt("backup_where_" + user(account), value).putString("backup_mark_" + user(account), "").remove("backup_try_" + user(account)).apply();
        }
    }

    /** When the last copy was written and checked, or confirmed by Telegram; 0 if never. */
    static long lastTime(int account) {
        return prefs().getLong("backup_time_" + user(account), 0);
    }

    static boolean isSending(int account) {
        Long since = sending.get(account);
        return since != null && Math.abs(System.currentTimeMillis() - since) < 3600_000L;
    }

    // ---- making ----

    /** Writes the file and reads it back: a backup that cannot be opened is worse than none. */
    static void create(int account, Done<Copy> callback) {
        long user = user(account);
        queue.postRunnable(() -> {
            Copy copy = new Copy();
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                Backup.Secret secret = secret(crypto);
                String name = "backup-" + crypto.secret("backup_series") + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".bin";
                copy.file = new File(Media.dir("out"), name);
                int count;
                try (FileOutputStream file = new FileOutputStream(copy.file)) {
                    OutputStream out = new BufferedOutputStream(file, 1 << 16);
                    count = Backup.write(out, secret, user, System.currentTimeMillis(), sink -> {
                        crypto.exportTo((key, value) -> {
                            sink.entry(key, value);
                            if (GroupCrypto.isText(key)) {
                                copy.texts.add(key);
                            }
                        });
                        for (long dialogId : Groups.lockedChats(account)) {
                            sink.entry("lock/" + dialogId, new byte[]{1});
                        }
                    });
                    out.flush();
                    file.getFD().sync();
                }
                copy.size = copy.file.length();
                int[] found = new int[1];
                try (InputStream in = new BufferedInputStream(new FileInputStream(copy.file), 1 << 16)) {
                    Backup.Header header = Backup.read(in, new Backup.Keyring(java.util.Collections.singletonList(secret), null, null), (key, value) -> {
                        if (copy.texts.contains(key)) {
                            found[0]++;
                        }
                    });
                    if (header.count != count || header.user != user || found[0] != copy.texts.size()) {
                        throw new IllegalStateException("the copy differs");
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
                error = "Не удалось сделать копию. Возможно, на телефоне мало места.";
                if (copy.file != null) {
                    copy.file.delete();
                }
            }
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> callback.done(problem == null ? copy : null, problem));
        });
    }

    /** Main thread. Saves where the user has chosen; wipes only after the last of the copies is safe. */
    static void save(int account, boolean wipe, Done<Copy> callback) {
        int where = where(account);
        if (where == SAVED) {
            sendToSaved(account, wipe, callback);
        } else if (where == PHONE) {
            saveToPhone(account, wipe, true, callback);
        } else {
            saveToPhone(account, false, false, (copy, error) -> {
                if (error != null) {
                    callback.done(null, error);
                } else {
                    sendToSaved(account, wipe, callback);
                }
            });
        }
    }

    // ---- Downloads/Backup ----

    private static final String FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Backup";
    private static volatile boolean tidied;

    /** Earlier copies lay in a folder with the name of the app, and the files had it too. They are only renamed. */
    static void tidy() {
        if (tidied || !phoneAvailable()) {
            return;
        }
        tidied = true;
        queue.postRunnable(() -> {
            for (Map.Entry<String, Uri> e : onPhone().entrySet()) {
                if (!e.getKey().startsWith("cryptogram-copy-")) {
                    continue;
                }
                try {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, e.getKey().replace("cryptogram-copy-", "backup-"));
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
                    ApplicationLoader.applicationContext.getContentResolver().update(e.getValue(), values, null, null);
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
            try {
                // does nothing if something is left inside
                new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Cryptogram").delete();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    /** @param last no other place comes after this one */
    private static void saveToPhone(int account, boolean wipe, boolean last, Done<Copy> callback) {
        if (isSending(account)) {
            callback.done(null, "Предыдущая копия ещё не готова.");
            return;
        }
        sending.put(account, System.currentTimeMillis());
        create(account, (copy, error) -> {
            if (error != null) {
                sending.remove(account);
                callback.done(null, error);
                return;
            }
            queue.postRunnable(() -> {
                boolean ok = toDownloads(copy.file);
                AndroidUtilities.runOnUIThread(() -> {
                    sending.remove(account);
                    if (!ok) {
                        copy.file.delete();
                        callback.done(null, "Не удалось записать файл в «Загрузки». Возможно, на телефоне мало места.");
                        return;
                    }
                    Pending p = new Pending();
                    p.copy = copy;
                    p.wipe = wipe;
                    p.callback = callback;
                    accepted(account, p, true, last);
                });
            });
        });
    }

    /** True only if the file has been read back and is the same. */
    private static boolean toDownloads(File file) {
        if (!phoneAvailable()) {
            return false;
        }
        ContentResolver resolver = ApplicationLoader.applicationContext.getContentResolver();
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            Uri target = uri;
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "w");
                 InputStream in = new FileInputStream(file); FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    out.write(buffer, 0, n);
                }
                out.getFD().sync();
            }
            if (!same(() -> new FileInputStream(file), () -> resolver.openInputStream(target))) {
                throw new IllegalStateException("written differently");
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) {
                throw new IllegalStateException("not published");
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignore) {
                }
            }
            return false;
        }
    }

    static boolean same(Opener one, Opener two) throws Exception {
        try (InputStream a = new BufferedInputStream(one.open(), 1 << 16); InputStream b = new BufferedInputStream(two.open(), 1 << 16)) {
            int x;
            do {
                x = a.read();
                if (x != b.read()) {
                    return false;
                }
            } while (x >= 0);
            return true;
        }
    }

    /** Name - address, the newest first. Android shows only the files that this installation has made. */
    private static LinkedHashMap<String, Uri> onPhone() {
        LinkedHashMap<String, Uri> result = new LinkedHashMap<>();
        if (!phoneAvailable()) {
            return result;
        }
        java.util.TreeMap<String, Uri> byDate = new java.util.TreeMap<>(java.util.Collections.reverseOrder());
        try (Cursor c = ApplicationLoader.applicationContext.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE 'backup-%' OR " + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE 'cryptogram-copy-%'", null, null)) {
            while (c != null && c.moveToNext()) {
                String name = c.getString(1);
                if (name != null && NAME.matcher(name).matches()) {
                    // date first, then the series
                    byDate.put(name.substring(name.length() - DATE) + name, ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        for (Map.Entry<String, Uri> e : byDate.entrySet()) {
            result.put(e.getKey().substring(DATE), e.getValue());
        }
        return result;
    }

    /** The file just made always stays, even if the clock was ahead when the others were made. */
    private static void removeOldOnPhone(String series, String fresh) {
        int same = 1;
        for (Map.Entry<String, Uri> e : onPhone().entrySet()) {
            if (!e.getKey().equals(fresh) && series(e.getKey()).equals(series) && ++same > KEEP) {
                try {
                    ApplicationLoader.applicationContext.getContentResolver().delete(e.getValue(), null, null);
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
    }

    static boolean hasOnPhone() {
        return !onPhone().isEmpty();
    }

    static List<Opener> phoneFiles() {
        List<Opener> list = new ArrayList<>();
        for (Uri uri : onPhone().values()) {
            list.add(opener(uri));
        }
        return list;
    }

    static Opener opener(Uri uri) {
        return () -> {
            InputStream in = ApplicationLoader.applicationContext.getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new java.io.FileNotFoundException();
            }
            return in;
        };
    }

    // ---- "Saved Messages" ----

    /**
     * Main thread. The callback comes when Telegram has accepted the file.
     * @param wipe after that remove from this phone exactly those texts that are in the copy
     */
    private static void sendToSaved(int account, boolean wipe, Done<Copy> callback) {
        if (isSending(account)) {
            callback.done(null, "Предыдущая копия ещё отправляется.");
            return;
        }
        sending.put(account, System.currentTimeMillis());
        create(account, (copy, error) -> {
            if (error != null) {
                sending.remove(account);
                callback.done(null, error);
                return;
            }
            Pending p = new Pending();
            p.copy = copy;
            p.wipe = wipe;
            p.callback = callback;
            pending.put(copy.file.getName(), p);
            watch(account);
            String caption = "Резервная копия. Не удаляйте этот файл.";
            SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(Media.outgoing(account, copy.file, copy.file.getName()), null,
                    copy.file.getPath(), user(account), null, null, caption, null, null, null, false, 0, 0, 0, null, null, false));
        });
    }

    private static void watch(int account) {
        if (!watched.add(account)) {
            return;
        }
        NotificationCenter center = NotificationCenter.getInstance(account);
        center.addObserver((id, a, args) -> {
            if (!(args[2] instanceof TLRPC.Message)) {
                return;
            }
            TLRPC.Message message = (TLRPC.Message) args[2];
            String name = name(message);
            Pending p = name == null ? null : pending.get(name);
            if (p == null || message.id <= 0 || message.media.document.id == 0 || message.media.document.size != p.copy.size) {
                return;
            }
            pending.remove(name);
            sending.remove(account);
            accepted(account, p, false, true);
        }, NotificationCenter.messageReceivedByServer);
        // the message stays in the chat with a red mark, Telegram offers to repeat it there
        center.addObserver((id, a, args) -> {
            MessageObject failed = null;
            ArrayList<MessageObject> last = MessagesController.getInstance(account).dialogMessage.get(user(account));
            if (last != null) {
                for (MessageObject m : last) {
                    if (m != null && args[0] instanceof Integer && m.getId() == (Integer) args[0]) {
                        failed = m;
                    }
                }
            }
            String name = failed == null ? null : name(failed.messageOwner);
            Pending p = name == null ? null : pending.get(name);
            if (p != null) {
                sending.remove(account);
                p.wipe = false;
                Done<Copy> callback = p.callback;
                p.callback = null;
                if (callback != null) {
                    callback.done(null, "Telegram не принял копию. Проверьте связь и попробуйте ещё раз. С телефона ничего не удалено.");
                }
            }
        }, NotificationCenter.messageSendError);
    }

    private static String name(TLRPC.Message message) {
        if (message == null || message.media == null || message.media.document == null) {
            return null;
        }
        String name = FileLoader.getDocumentFileName(message.media.document);
        return name != null && NAME.matcher(name).matches() ? name : null;
    }

    private static String series(String name) {
        Matcher matcher = NAME.matcher(name);
        return matcher.matches() ? matcher.group(1) : "";
    }

    private static void accepted(int account, Pending p, boolean onPhone, boolean last) {
        SharedPreferences.Editor editor = prefs().edit().putLong("backup_time_" + user(account), System.currentTimeMillis()).remove("backup_texts_" + user(account));
        if (last) {
            // otherwise, if the second place fails, tomorrow's copy would find nothing new
            editor.putString("backup_mark_" + user(account), GroupCrypto.mark(p.wipe ? new HashSet<>() : p.copy.texts));
        }
        editor.apply();
        String fileName = p.copy.file.getName(), series = series(fileName);
        AndroidUtilities.runOnUIThread(() -> p.copy.file.delete(), 5000);
        Runnable finish = () -> {
            if (p.callback != null) {
                p.callback.done(p.copy, null);
            }
        };
        if (!p.wipe) {
            if (onPhone) {
                queue.postRunnable(() -> removeOldOnPhone(series, fileName));
            } else {
                removeOld(account, series);
            }
            finish.run();
            return;
        }
        queue.postRunnable(() -> {
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                // first the new series: if the app is stopped here, the full copy is already safe from being replaced
                newSeries(crypto);
                crypto.setFlag("wiped", true);
                List<String> part = new ArrayList<>();
                for (String key : p.copy.texts) {
                    part.add(key);
                    if (part.size() == 200) {
                        crypto.deleteTexts(part);
                        part.clear();
                    }
                }
                crypto.deleteTexts(part);
                crypto.compact();
            } catch (Throwable e) {
                FileLog.e(e);
                error = "Копия сделана, но не все тексты удалось удалить с телефона.";
            }
            Groups.forgetShown();
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                refresh(account);
                if (problem == null) {
                    finish.run();
                } else if (p.callback != null) {
                    p.callback.done(null, problem);
                }
            });
        });
    }

    /** Two newest files of the same series stay, everything else in "Saved Messages" is not touched. */
    private static void removeOld(int account, String series) {
        list(account, (messages, error) -> {
            if (error != null) {
                return;
            }
            ArrayList<Integer> old = new ArrayList<>();
            int same = 0;
            for (TLRPC.Message message : messages) {
                if (series(name(message)).equals(series) && ++same > KEEP) {
                    old.add(message.id);
                }
            }
            if (!old.isEmpty()) {
                MessagesController.getInstance(account).deleteMessages(old, null, null, user(account), 0, true, 0);
            }
        });
    }

    /** Called whenever an encrypted message is opened: once a day a copy is made if there is something new. */
    static void touch(int account) {
        long user = user(account);
        if (!isAuto(account) || Duress.isActive() || isSending(account)
                || Math.abs(System.currentTimeMillis() - prefs().getLong("backup_try_" + user, 0)) < DAY || !scheduled.add(account)) {
            return;
        }
        queue.postRunnable(() -> {
            scheduled.remove(account);
            try {
                GroupCrypto crypto = Groups.crypto(account);
                if (user(account) != user || crypto == null || secret(crypto) == null || !isAuto(account) || Duress.isActive()) {
                    return;
                }
                prefs().edit().putLong("backup_try_" + user, System.currentTimeMillis()).apply();
                boolean lost = where(account) != SAVED;
                for (String name : lost ? onPhone().keySet() : new HashSet<String>()) {
                    lost &= !series(name).equals(crypto.secret("backup_series"));
                }
                if (!lost && crypto.markTexts().equals(prefs().getString("backup_mark_" + user, GroupCrypto.mark(new HashSet<>())))) {
                    return;
                }
                AndroidUtilities.runOnUIThread(() -> save(account, false, (copy, error) -> {
                    if (error != null) {
                        FileLog.e("cryptogram backup: " + error);
                    }
                }));
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }, 60_000);
    }

    // ---- restoring ----

    /** Backup files in "Saved Messages", the newest first. */
    private static void list(int account, Done<List<TLRPC.Message>> callback) {
        page(account, 0, 20, new ArrayList<>(), callback);
    }

    private static void page(int account, int offset, int left, List<TLRPC.Message> found, Done<List<TLRPC.Message>> callback) {
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = new TLRPC.TL_inputPeerSelf();
        req.q = "";
        req.filter = new TLRPC.TL_inputMessagesFilterDocument();
        req.offset_id = offset;
        req.limit = 100;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                callback.done(null, "Не удалось открыть «Избранное». Проверьте связь.");
                return;
            }
            ArrayList<TLRPC.Message> messages = ((TLRPC.messages_Messages) response).messages;
            int oldest = offset;
            for (TLRPC.Message message : messages) {
                oldest = oldest == 0 ? message.id : Math.min(oldest, message.id);
                // somebody else's file forwarded here is not ours
                if (name(message) != null && message.fwd_from == null && message.media.document.size <= MAX_BYTES) {
                    message.dialog_id = user(account);
                    found.add(message);
                }
            }
            if (messages.size() < 100 || left <= 1 || oldest == offset) {
                found.sort((a, b) -> Integer.compare(b.id, a.id));
                callback.done(found, null);
            } else {
                page(account, oldest, left - 1, found, callback);
            }
        }));
    }

    /** Main thread. All series are read, because after a cleaning the older texts are only in an older series. */
    static void restoreFromSaved(int account, Backup.Keyring keys, Done<Restored> callback) {
        list(account, (messages, error) -> {
            if (error != null || messages.isEmpty()) {
                callback.done(null, error != null ? error : "В «Избранном» нет резервных копий Cryptogram.");
                return;
            }
            nextFile(account, keys, messages, 0, new HashSet<>(), new Restored(), null, callback);
        });
    }

    private static void nextFile(int account, Backup.Keyring keys, List<TLRPC.Message> messages, int index, Set<String> ready, Restored sum, String lastError, Done<Restored> callback) {
        if (index >= messages.size()) {
            if (sum.files > 0) {
                finishRestore(account, keys, sum, callback);
            } else {
                callback.done(sum.otherCode > 0 ? sum : null, sum.otherCode > 0 ? "Пароль или код не подходит." : lastError);
            }
            return;
        }
        TLRPC.Message message = messages.get(index);
        String series = series(name(message));
        if (ready.contains(series)) {
            nextFile(account, keys, messages, index + 1, ready, sum, lastError, callback);
            return;
        }
        download(account, message, file -> {
            if (file == null) {
                sum.failed++;
                nextFile(account, keys, messages, index + 1, ready, sum, "Не удалось скачать копию. Проверьте связь.", callback);
                return;
            }
            read(account, keys, () -> new FileInputStream(file), (one, error) -> {
                if (error == null) {
                    ready.add(series);
                    sum.files++;
                    sum.added += one.added;
                    sum.time = Math.max(sum.time, one.time);
                } else if (one != null) {
                    ready.add(series);
                    sum.otherCode++;
                    sum.needPassword |= one.needPassword;
                    sum.needCode |= one.needCode;
                } else {
                    sum.failed++;
                }
                nextFile(account, keys, messages, index + 1, ready, sum, error, callback);
            });
        });
    }

    private static void download(int account, TLRPC.Message message, Utilities.Callback<File> callback) {
        FileLoader loader = FileLoader.getInstance(account);
        TLRPC.Document document = message.media.document;
        for (boolean cache : new boolean[]{false, true}) {
            File file = loader.getPathToAttach(document, cache);
            if (file != null && file.isFile() && file.length() == document.size) {
                callback.run(file);
                return;
            }
        }
        MessageObject parent = new MessageObject(account, message, false, false);
        new Media.Download(account, FileLoader.getAttachFileName(document), callback::run)
                .start(() -> loader.loadFile(document, parent, FileLoader.PRIORITY_HIGH, 0));
    }

    static void restoreFromFiles(int account, Backup.Keyring keys, List<Opener> files, Done<Restored> callback) {
        nextOpener(account, keys, files, 0, new Restored(), null, callback);
    }

    private static void nextOpener(int account, Backup.Keyring keys, List<Opener> files, int index, Restored sum, String lastError, Done<Restored> callback) {
        if (index >= files.size()) {
            if (sum.files > 0) {
                finishRestore(account, keys, sum, callback);
            } else {
                callback.done(sum.otherCode > 0 ? sum : null, lastError == null ? "Файлы не найдены." : sum.otherCode > 0 ? "Пароль или код не подходит." : lastError);
            }
            return;
        }
        read(account, keys, files.get(index), (one, error) -> {
            if (error == null) {
                sum.files++;
                sum.added += one.added;
                sum.time = Math.max(sum.time, one.time);
            } else if (one != null) {
                sum.otherCode++;
                    sum.needPassword |= one.needPassword;
                    sum.needCode |= one.needCode;
            } else {
                sum.failed++;
            }
            nextOpener(account, keys, files, index + 1, sum, error == null ? lastError : error, callback);
        });
    }

    /** With a wrong code the result is not null and the error is not null. */
    private static void read(int account, Backup.Keyring keys, Opener opener, Done<Restored> callback) {
        long user = user(account);
        queue.postRunnable(() -> {
            Restored result = new Restored();
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                // the whole file is checked before anything is changed
                Backup.Header header;
                try (InputStream in = new BufferedInputStream(opener.open(), 1 << 16)) {
                    header = Backup.read(in, keys, (key, value) -> {});
                }
                if (header.user != user) {
                    throw new IllegalArgumentException();
                }
                Map<String, byte[]> part = new LinkedHashMap<>();
                try (InputStream in = new BufferedInputStream(opener.open(), 1 << 16)) {
                    Backup.read(in, keys, (key, value) -> {
                        if (key.startsWith("lock/")) {
                            Groups.restoreLock(account, Long.parseLong(key.substring(5)));
                            return;
                        }
                        part.put(key, value);
                        if (part.size() == 200) {
                            result.added += crypto.importAll(part);
                            part.clear();
                        }
                    });
                }
                result.added += crypto.importAll(part);
                result.files = 1;
                result.time = header.time;
            } catch (Backup.WrongCodeException e) {
                result.otherCode = 1;
                result.needPassword = e.password;
                result.needCode = !e.password;
                error = "Пароль или код не подходит.";
            } catch (IllegalArgumentException e) {
                error = "Эта копия сделана в другом аккаунте Telegram.";
            } catch (GeneralSecurityException e) {
                error = "Файл копии повреждён.";
            } catch (Throwable e) {
                FileLog.e(e);
                error = "Файл не читается или это не копия Cryptogram.";
            }
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> callback.done(problem == null || result.otherCode > 0 ? result : null, problem));
        });
    }

    private static void finishRestore(int account, Backup.Keyring keys, Restored sum, Done<Restored> callback) {
        queue.postRunnable(() -> {
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                if (secret(crypto) == null && keys.opened != null) {
                    setSecret(account, keys.opened);
                } else if (sum.added > 0) {
                    newSeries(crypto);
                }
                if (sum.failed == 0 && sum.otherCode == 0) {
                    crypto.setFlag("wiped", false);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                error = "Не удалось сохранить настройки копии.";
            }
            Groups.forgetShown();
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                refresh(account);
                callback.done(problem == null ? sum : null, problem);
            });
        });
    }

    private static void refresh(int account) {
        for (long dialogId : Groups.lockedChats(account)) {
            Groups.refreshPreview(account, dialogId);
        }
    }

    // ---- files on this phone ----

    static final class Sizes {
        long total;
        /** group - bytes */
        final Map<Long, Long> groups = new LinkedHashMap<>();
    }

    private static Map<String, Long> owners(int account) {
        Map<String, Long> owners = new HashMap<>();
        GroupCrypto crypto = Groups.crypto(account);
        if (crypto != null) {
            crypto.eachFile((group, bytes) -> {
                FileCrypto.Info info = FileCrypto.Info.decode(bytes);
                if (info != null) {
                    owners.put(FileCrypto.diskName(info).substring(0, 32), group);
                }
            });
        }
        return owners;
    }

    private static Long owner(Map<String, Long> owners, File file) {
        return file.getName().length() < 32 ? null : owners.get(file.getName().substring(0, 32));
    }

    static void measure(int account, Done<Sizes> callback) {
        queue.postRunnable(() -> {
            Sizes sizes = new Sizes();
            try {
                Map<String, Long> owners = owners(account);
                File[] files = Media.dir("in").listFiles();
                if (files != null) {
                    for (File file : files) {
                        sizes.total += file.length();
                        Long group = owner(owners, file);
                        if (group != null) {
                            Long sum = sizes.groups.get(group);
                            sizes.groups.put(group, (sum == null ? 0 : sum) + file.length());
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> callback.done(sizes, null));
        });
    }

    /** Decrypted files only; the keys stay, so that Telegram can bring them back. group == 0: of all chats and accounts. */
    static void deleteFiles(int account, long group, Done<Long> callback) {
        queue.postRunnable(() -> {
            long freed = 0;
            try {
                Map<String, Long> owners = group == 0 ? null : owners(account);
                File[] files = Media.dir("in").listFiles();
                if (files != null) {
                    for (File file : files) {
                        boolean inWork = file.getName().endsWith(".part") && System.currentTimeMillis() - file.lastModified() < 3600_000L;
                        if (inWork || group != 0 && !Long.valueOf(group).equals(owner(owners, file))) {
                            continue;
                        }
                        long size = file.length();
                        if (file.delete()) {
                            freed += size;
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            long result = freed;
            AndroidUtilities.runOnUIThread(() -> {
                ImageLoader.getInstance().clearMemory();
                callback.done(result, null);
            });
        });
    }
}
