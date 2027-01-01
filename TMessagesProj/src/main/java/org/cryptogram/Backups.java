package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.UserConfig;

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

final class Backups {

    private static final Pattern NAME = Pattern.compile("(?:backup|cryptogram-copy)-([0-9a-f]{8})-[0-9]{8}-[0-9]{6}\\.bin");
    private static final long SOON = 15_000L, INTERVAL = 10 * 60_000L;
    private static final int DATE = 19;

    private static final DispatchQueue queue = new DispatchQueue("cryptogramBackup");
    private static final Map<Integer, Long> sending = new ConcurrentHashMap<>();
    private static final Map<Integer, Runnable> scheduled = new ConcurrentHashMap<>();

    private Backups() {}

    interface Done<T> {
        void done(T result, String error);
    }

    interface Opener {
        InputStream open() throws Exception;
    }

    static final class Copy {
        File file;
        long size;
        Set<String> texts = new HashSet<>();
        Set<String> all = new HashSet<>();
        String mark;
    }

    static final class Restored {
        int files, added, otherCode, failed;
        final Set<String> texts = new HashSet<>();
        int foreign;
        boolean needPassword, needCode;
        long time;
    }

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

    static List<Integer> otherAccounts(int account) {
        List<Integer> others = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a != account && UserConfig.getInstance(a).isClientActivated() && Groups.crypto(a) != null && secret(a) != null) {
                others.add(a);
            }
        }
        return others;
    }

    static void changeOthers(List<Integer> accounts, Backup.Secret secret, Done<List<Integer>> callback) {
        queue.postRunnable(() -> {
            List<Integer> changed = new ArrayList<>(), failed = new ArrayList<>();
            for (int account : accounts) {
                try {
                    setSecret(account, secret);
                    changed.add(account);
                } catch (Throwable e) {
                    FileLog.e(e);
                    failed.add(account);
                }
            }
            AndroidUtilities.runOnUIThread(() -> saveNext(changed, failed, callback));
        });
    }

    private static void saveNext(List<Integer> accounts, List<Integer> failed, Done<List<Integer>> callback) {
        if (accounts.isEmpty()) {
            callback.done(failed, null);
            return;
        }
        int account = accounts.remove(0);
        save(account, false, (copy, error) -> {
            if (error != null) {
                if (isAuto(account)) {
                    prefs().edit().remove("backup_try_" + user(account)).apply();
                    touch(account);
                } else {
                    failed.add(account);
                }
            }
            saveNext(accounts, failed, callback);
        });
    }

    static void makePassword(String password, Done<Backup.Secret> callback) {
        queue.postRunnable(() -> {
            Backup.Secret secret = null;
            try {
                secret = Backup.Secret.ofPassword(password);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            Backup.Secret result = secret;
            AndroidUtilities.runOnUIThread(() -> callback.done(result, result == null ? t("err.memory") : null));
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
            AndroidUtilities.runOnUIThread(() -> callback.done(result, result == null ? t("err.memory") : null));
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

    static boolean phoneAvailable() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static long lastTime(int account) {
        return prefs().getLong("backup_time_" + user(account), 0);
    }

    static boolean isSending(int account) {
        Long since = sending.get(account);
        return since != null && Math.abs(System.currentTimeMillis() - since) < 3600_000L;
    }

    static void create(int account, Done<Copy> callback) {
        long user = user(account);
        queue.postRunnable(() -> {
            Copy copy = null;
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                try {
                    copy = make(account, user, crypto);
                } catch (GroupCrypto.DamagedException e) {
                    FileLog.e(e);
                    newSeries(crypto);
                    crypto.dropDamaged(e.keys);
                    copy = make(account, user, crypto);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                error = t(e instanceof OutOfMemoryError ? "err.memory" : "err.copy");
            }
            Copy result = copy;
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> callback.done(result, problem));
        });
    }

    private static Copy make(int account, long user, GroupCrypto crypto) throws Exception {
        Copy copy = new Copy();
        Set<String> news = new HashSet<>();
        Backup.Secret secret = secret(crypto);
        String name = "backup-" + crypto.secret("backup_series") + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".bin";
        copy.file = new File(Media.dir("out"), name);
        boolean ok = false;
        try {
            int count;
            try (FileOutputStream file = new FileOutputStream(copy.file)) {
                OutputStream out = new BufferedOutputStream(file, 1 << 16);
                count = Backup.write(out, secret, user, System.currentTimeMillis(), sink -> {
                    crypto.exportTo((key, value) -> {
                        sink.entry(key, value);
                        if (GroupCrypto.isText(key)) {
                            copy.texts.add(key);
                        }
                        if (GroupCrypto.isText(key) || GroupCrypto.isSafeKey(key)) {
                            copy.all.add(key);
                        }
                        if (GroupCrypto.isNews(key)) {
                            news.add(GroupCrypto.newsName(key, value));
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
            copy.mark = GroupCrypto.mark(news);
            int[] found = new int[1];
            try (InputStream in = new BufferedInputStream(new FileInputStream(copy.file), 1 << 16)) {
                Backup.Header header = Backup.read(in, new Backup.Keyring(java.util.Collections.singletonList(secret), null, null), (key, value) -> {
                    if (copy.all.contains(key)) {
                        found[0]++;
                    }
                });
                if (header.count != count || header.user != user || found[0] != copy.all.size()) {
                    throw new IllegalStateException("the copy differs");
                }
            }
            ok = true;
            return copy;
        } finally {
            if (!ok) {
                copy.file.delete();
            }
        }
    }

    private static final String FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Backup";
    private static volatile boolean tidied;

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
                new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Cryptogram").delete();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    static void save(int account, boolean wipe, Done<Copy> callback) {
        if (!phoneAvailable()) {
            callback.done(null, t("err.android"));
            return;
        }
        if (isSending(account)) {
            callback.done(null, t("err.previous"));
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
                        callback.done(null, t("err.downloads"));
                        return;
                    }
                    accepted(account, copy, wipe, callback);
                });
            });
        });
    }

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

    private static void removeOldOnPhone(String fresh) {
        Map<String, Uri> files = onPhone();
        for (String name : outdated(files.keySet(), fresh)) {
            try {
                ApplicationLoader.applicationContext.getContentResolver().delete(files.get(name), null, null);
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
    }

    static List<String> outdated(java.util.Collection<String> names, String fresh) {
        List<String> old = new ArrayList<>();
        boolean kept = false;
        for (String name : names) {
            if (name.equals(fresh) || series(name).isEmpty() || !series(name).equals(series(fresh))) {
                continue;
            }
            if (!kept && day(name).compareTo(day(fresh)) < 0) {
                kept = true;
            } else {
                old.add(name);
            }
        }
        if (!kept && !old.isEmpty()) {
            old.remove(0);
        }
        return old;
    }

    private static String day(String name) {
        return name.substring(name.length() - DATE, name.length() - DATE + 8);
    }

    static boolean hasOnPhone() {
        return !onPhone().isEmpty();
    }

    static boolean isCopy(String name) {
        return name != null && name.matches("(?i)(backup|cryptogram-copy)-[0-9a-f]{8}-[0-9]{8}-[0-9]{6}\\D.*") && !name.endsWith(".part");
    }

    static List<Opener> filesIn(Uri folder) {
        List<Opener> list = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder));
        try (Cursor c = ApplicationLoader.applicationContext.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                if (isCopy(c.getString(1))) {
                    list.add(opener(DocumentsContract.buildDocumentUriUsingTree(folder, c.getString(0))));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return list;
    }

    static void find(Uri folder, Done<List<Opener>> callback) {
        queue.postRunnable(() -> {
            List<Opener> files = filesIn(folder);
            AndroidUtilities.runOnUIThread(() -> callback.done(files, files.isEmpty() ? t("err.noFiles") : null));
        });
    }

    static boolean isTaken(Opener file) {
        try (InputStream in = file.open()) {
            return in.read() >= 0;
        } catch (Throwable e) {
            return false;
        }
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

    private static String series(String name) {
        Matcher matcher = NAME.matcher(name);
        return matcher.matches() ? matcher.group(1) : "";
    }

    private static void accepted(int account, Copy copy, boolean wipe, Done<Copy> callback) {
        prefs().edit().putLong("backup_time_" + user(account), System.currentTimeMillis())
                .putString("backup_mark_" + user(account), wipe ? GroupCrypto.mark(new HashSet<>()) : copy.mark)
                .remove("backup_fail_" + user(account)).remove("backup_texts_" + user(account)).remove("backup_where_" + user(account)).apply();
        String fileName = copy.file.getName();
        AndroidUtilities.runOnUIThread(() -> copy.file.delete(), 5000);
        Runnable finish = () -> {
            callback.done(copy, null);
        };
        if (!wipe) {
            queue.postRunnable(() -> removeOldOnPhone(fileName));
            finish.run();
            return;
        }
        queue.postRunnable(() -> {
            String error = null;
            try {
                GroupCrypto crypto = Groups.crypto(account);
                newSeries(crypto);
                crypto.setFlag("wiped", true);
                crypto.stopWaiting();
                List<String> part = new ArrayList<>();
                for (String key : copy.all) {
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
                error = t("err.notAllDeleted");
            }
            Groups.forgetShown();
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                refresh(account);
                if (problem == null) {
                    finish.run();
                } else {
                    callback.done(null, problem);
                }
            });
        });
    }

    static void onSafeKey(int account) {
        GroupCrypto crypto = Groups.crypto(account);
        if (crypto != null && crypto.flag("safe_new")) {
            crypto.setFlag("safe_new", false);
            prefs().edit().remove("backup_try_" + user(account)).apply();
            touch(account);
        }
    }

    static void touch(int account) {
        long user = user(account);
        if (user == 0 || !isAuto(account) || !phoneAvailable() || Duress.isActive() || scheduled.containsKey(account)) {
            return;
        }
        Runnable task = () -> {
            scheduled.remove(account);
            copyIfNew(account, user);
        };
        if (scheduled.putIfAbsent(account, task) == null) {
            queue.postRunnable(task, delay(prefs().getLong("backup_try_" + user, 0), System.currentTimeMillis()));
        }
    }

    static long delay(long last, long now) {
        return last <= 0 || last > now ? SOON : Math.max(SOON, last + INTERVAL - now);
    }

    static void onLeave() {
        for (Runnable task : scheduled.values()) {
            queue.cancelRunnable(task);
            queue.postRunnable(task);
        }
    }

    private static void copyIfNew(int account, long user) {
        try {
            GroupCrypto crypto = Groups.crypto(account);
            if (user(account) != user || crypto == null || secret(crypto) == null || !isAuto(account) || Duress.isActive()) {
                return;
            }
            prefs().edit().putLong("backup_try_" + user, System.currentTimeMillis()).apply();
            if (isSending(account)) {
                touch(account);
                return;
            }
            if (crypto.countTexts() == 0 && !crypto.hasSafe() && crypto.notes().isEmpty()) {
                return;
            }
            String mark = crypto.markTexts();
            boolean lost = true;
            for (String name : onPhone().keySet()) {
                lost &= !series(name).equals(crypto.secret("backup_series"));
            }
            if (!lost && mark.equals(prefs().getString("backup_mark_" + user, ""))) {
                prefs().edit().remove("backup_fail_" + user).apply();
                return;
            }
            AndroidUtilities.runOnUIThread(() -> save(account, false, (copy, error) -> {
                if (error != null) {
                    FileLog.e("cryptogram backup: " + error);
                    failedByItself(user);
                }
            }));
        } catch (Throwable e) {
            FileLog.e(e);
            failedByItself(user);
        }
    }

    private static void failedByItself(long user) {
        if (!prefs().contains("backup_fail_" + user)) {
            prefs().edit().putLong("backup_fail_" + user, System.currentTimeMillis()).apply();
        }
    }

    static void restoreFromFiles(int account, Backup.Keyring keys, List<Opener> files, Done<Restored> callback) {
        long user = user(account);
        queue.postRunnable(() -> {
            Restored sum = new Restored();
            List<Checked> good = new ArrayList<>();
            String error = null;
            for (Opener file : files) {
                try (InputStream in = new BufferedInputStream(file.open(), 1 << 16)) {
                    Backup.Header header = Backup.read(in, keys, (key, value) -> {});
                    if (header.user == user) {
                        good.add(new Checked(file, header.time));
                    } else {
                        sum.foreign++;
                        error = t("err.account");
                    }
                } catch (Throwable e) {
                    error = failed(sum, e);
                }
            }
            newestFirst(good);
            for (Checked file : good) {
                try {
                    add(account, keys, file.file, sum);
                    sum.files++;
                    sum.time = Math.max(sum.time, file.time);
                } catch (IllegalStateException | android.database.SQLException e) {
                    FileLog.e(e);
                    sum.failed++;
                    error = t("err.notAdded");
                } catch (Throwable e) {
                    error = failed(sum, e);
                }
            }
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (sum.files > 0) {
                    finishRestore(account, keys, sum, callback);
                } else {
                    boolean closed = sum.otherCode > 0 && good.isEmpty();
                    callback.done(closed ? sum : null, closed ? t("err.secret") : problem == null ? t("err.noFiles") : problem);
                }
            });
        });
    }

    static final class Checked {
        final Opener file;
        final long time;
        Checked(Opener file, long time) { this.file = file; this.time = time; }
    }

    static void newestFirst(List<Checked> files) {
        java.util.Collections.sort(files, (a, b) -> Long.compare(b.time, a.time));
    }

    private static String failed(Restored sum, Throwable e) {
        if (e instanceof Backup.WrongCodeException) {
            sum.otherCode++;
            sum.needPassword |= ((Backup.WrongCodeException) e).password;
            sum.needCode |= !((Backup.WrongCodeException) e).password;
            return t("err.secret");
        }
        sum.failed++;
        FileLog.e(e);
        return t(e instanceof OutOfMemoryError ? "err.memory" : e instanceof GeneralSecurityException ? "err.damaged" : "err.notCopy");
    }

    private static void add(int account, Backup.Keyring keys, Opener file, Restored sum) throws Exception {
        GroupCrypto crypto = Groups.crypto(account);
        Map<String, byte[]> part = new LinkedHashMap<>();
        try (InputStream in = new BufferedInputStream(file.open(), 1 << 16)) {
            Backup.read(in, keys, (key, value) -> {
                if (key.startsWith("lock/")) {
                    Groups.restoreLock(account, Long.parseLong(key.substring(5)));
                    return;
                }
                if (GroupCrypto.isText(key)) {
                    sum.texts.add(key);
                }
                part.put(key, value);
                if (part.size() == 200) {
                    sum.added += crypto.importAll(part);
                    part.clear();
                }
            });
        }
        sum.added += crypto.importAll(part);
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
                error = t("err.settings");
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

    static final class Sizes {
        long total;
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
