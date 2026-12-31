package org.cryptogram;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLiteException;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;

public final class Vault {

    static final int FINE = 0, NO_SPACE = 1, FAILED = 2;

    private static final String ALIAS = "cryptogram_files";
    private static final String KEY = "vault_key", BOXED = "vault_key_box", ON = "vault_on", MEMORY = "vault_memory", USED = "vault_memory_used_", OFFERED = "vault_offered", FAILS = "vault_fails", SINCE = "vault_fails_since";
    private static final byte[] PLAIN = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MARK = "CRYPTOGRAM SEAL1".getBytes(StandardCharsets.US_ASCII);
    private static final int SESSION_MARKER = 0x40000000;
    private static final int TRIES = 10, PAUSE = 300, MAX_FAILS = 5;
    private static final long FAIL_TIME = 10 * 60_000L;
    private static final long SPARE_SPACE = 20L * 1024 * 1024;

    private static final String MIRROR = "cryptogram_";
    private static final String SECRET = ">= 4611686018427387904";
    static final Map<String, String> KEPT = new LinkedHashMap<>();
    static final String[] IN_MEMORY = {
            "messages_v2", "messages_topics", "messages_holes", "messages_holes_topics",
            "media_v4", "media_topics", "media_holes_v2", "media_holes_topics", "media_counts_v2", "media_counts_topics",
            "dialogs", "saved_dialogs", "topics", "dialog_filter_cache",
            "scheduled_messages_v2", "quick_replies_messages", "welcome_messages", "ephemeral_messages", "business_replies",
            "chat_pinned_v2", "chat_pinned_count", "bot_keyboard", "bot_keyboard_topics", "tag_message_id",
            "enc_tasks_v4", "randoms_v2", "unread_push_messages", "polls_v2", "webpage_pending_v2",
            "reaction_mentions", "reaction_mentions_topics", "poll_votes_mentions", "poll_votes_mentions_topics",
            "sent_files_v2", "news_feed_messages", "news_feed_state", "widget_state", "widget_heights", "download_queue", "botcache",
    };

    static {
        KEPT.put("messages_v2", "uid " + SECRET + " OR mid < 0");
        KEPT.put("scheduled_messages_v2", "mid < 0");
        KEPT.put("randoms_v2", "uid " + SECRET + " OR mid < 0");
        KEPT.put("media_v4", "uid " + SECRET);
        KEPT.put("enc_tasks_v4", "uid " + SECRET);
        KEPT.put("dialogs", "did " + SECRET);
    }

    private static Boolean on, memory;
    private static byte[] master;
    private static boolean loaded;
    private static volatile int problem = FINE;
    private static final int[] refresh = new int[UserConfig.MAX_ACCOUNT_COUNT];

    private Vault() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_vault", Activity.MODE_PRIVATE);
    }

    static synchronized boolean on() {
        if (on == null) {
            if (!prefs().contains(ON)) {
                prefs().edit().putBoolean(ON, isFresh()).commit();
            }
            on = prefs().getBoolean(ON, false);
        }
        return on;
    }

    static synchronized boolean memory() {
        if (memory == null) {
            memory = prefs().getBoolean(MEMORY, false);
        }
        return memory && on();
    }

    private static boolean isFresh() {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            for (String name : new String[]{"cache4.db", "tgnet.dat"}) {
                if (new File(folder(account), name).length() > 0) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean wanted() {
        on();
        return prefs().getBoolean(ON, false);
    }

    static boolean memoryWanted() {
        return wanted() && prefs().getBoolean(MEMORY, false);
    }

    static boolean mustOffer() {
        return !wanted() && !prefs().getBoolean(OFFERED, false);
    }

    static void setOffered() {
        prefs().edit().putBoolean(OFFERED, true).apply();
    }

    static void want(boolean value) {
        on();
        prefs().edit().putBoolean(ON, value).commit();
    }

    static void wantMemory(boolean value) {
        memory();
        prefs().edit().putBoolean(MEMORY, value).commit();
    }

    static boolean needsRestart() {
        return wanted() != on() || memoryWanted() != memory();
    }

    static int problem() {
        return problem;
    }

    private static synchronized byte[] master() {
        if (!loaded) {
            if (Box.isClosed()) {
                android.os.Process.killProcess(android.os.Process.myPid());
                throw new IllegalStateException("the box is closed");
            }
            final byte[] saved = saved();
            if (saved != null) {
                master = unlock(saved);
            }
            if (master == null && on()) {
                try {
                    master = create();
                } catch (Throwable e) {
                    FileLog.e(e);
                    problem = FAILED;
                    on = false;
                }
            }
            loaded = true;
        }
        return master;
    }

    private static byte[] saved() {
        final String boxed = prefs().getString(BOXED, null), plain = prefs().getString(KEY, null);
        if (boxed == null) {
            return plain == null ? null : Base64.decode(plain, Base64.NO_WRAP);
        }
        try {
            return Box.open("files", Base64.decode(boxed, Base64.NO_WRAP));
        } catch (Exception e) {
            FileLog.e(e);
            forget();
            return null;
        }
    }

    static boolean hasKey() {
        return prefs().contains(KEY) || prefs().contains(BOXED);
    }

    static boolean layer(boolean on) {
        final String from = on ? KEY : BOXED, to = on ? BOXED : KEY;
        final String saved = prefs().getString(from, null);
        if (saved == null) {
            return true;
        }
        try {
            final byte[] value = Base64.decode(saved, Base64.NO_WRAP);
            final byte[] result = on ? Box.seal("files", value) : Box.open("files", value);
            return prefs().edit().putString(to, Base64.encodeToString(result, Base64.NO_WRAP)).remove(from).commit();
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static KeyStore keyStore() throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        return keyStore;
    }

    private static byte[] create() throws Exception {
        final KeyStore keyStore = keyStore();
        if (!keyStore.containsAlias(ALIAS)) {
            final KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build());
            generator.generateKey();
        }
        final byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, (SecretKey) keyStore.getKey(ALIAS, null));
        final byte[] sealed = cipher.doFinal(key), iv = cipher.getIV();
        final byte[] value = Arrays.copyOf(iv, iv.length + sealed.length);
        System.arraycopy(sealed, 0, value, iv.length, sealed.length);
        if (iv.length != 12 || !Arrays.equals(open(value), key)) {
            throw new IllegalStateException("the key does not open");
        }
        if (!prefs().edit().putString(KEY, Base64.encodeToString(value, Base64.NO_WRAP)).commit()) {
            throw new IOException("the key is not saved");
        }
        if (Box.active()) {
            layer(true);
        }
        return key;
    }

    private static byte[] open(byte[] sealed) throws Exception {
        final SecretKey wrap = (SecretKey) keyStore().getKey(ALIAS, null);
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, wrap, new GCMParameterSpec(128, sealed, 0, 12));
        return cipher.doFinal(sealed, 12, sealed.length - 12);
    }

    private static byte[] unlock(byte[] sealed) {
        boolean lost = false;
        for (int i = 0; i < TRIES && !lost; i++) {
            try {
                final byte[] key = open(sealed);
                if (prefs().contains(FAILS)) {
                    prefs().edit().remove(FAILS).remove(SINCE).commit();
                }
                return key;
            } catch (Throwable e) {
                FileLog.e(e);
                try {
                    lost = CryptoDb.isGone(keyStore(), ALIAS);
                    Thread.sleep(PAUSE);
                } catch (Throwable ignore) {
                    lost = false;
                }
            }
        }
        final int fails = prefs().getInt(FAILS, 0) + 1;
        final long now = System.currentTimeMillis(), since = prefs().getLong(SINCE, now);
        if (!lost && (fails < MAX_FAILS || Math.abs(now - since) < FAIL_TIME)) {
            prefs().edit().putInt(FAILS, fails).putLong(SINCE, since).commit();
            android.os.Process.killProcess(android.os.Process.myPid());
            throw new IllegalStateException("Keystore does not answer");
        }
        forget();
        return null;
    }

    private static void forget() {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            final File folder = folder(account);
            for (String name : new String[]{"cache4.db", "file_to_path.db", "file_to_path_backup.db"}) {
                final File file = new File(folder, name);
                if (file.length() > 0 && isSealed(file)) {
                    delete(file);
                }
            }
            for (String name : new String[]{"tgnet.dat", "tgnet_engine.dat", "cdnkeys.dat"}) {
                for (File file : new File[]{new File(folder, name), new File(folder, name + ".bak")}) {
                    if (isSealedSession(file)) {
                        file.delete();
                    }
                }
            }
        }
        Sealed.forget();
        prefs().edit().remove(KEY).remove(BOXED).remove(FAILS).remove(SINCE).commit();
    }

    private static File folder(int account) {
        final File files = ApplicationLoader.getFilesDirFixed();
        return account == 0 ? files : new File(files, "account" + account);
    }

    private static byte[] key(byte[] master, String purpose) {
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] crypt(int mode, String purpose, byte[] nonce, byte[] data) throws Exception {
        final byte[] master = master();
        if (master == null) {
            throw new IllegalStateException("no key");
        }
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key(master, purpose), "AES"), new GCMParameterSpec(128, nonce));
        return cipher.doFinal(data);
    }

    static byte[] seal(String purpose, byte[] data) throws Exception {
        final byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        final byte[] sealed = crypt(Cipher.ENCRYPT_MODE, purpose, nonce, data), out = Arrays.copyOf(nonce, nonce.length + sealed.length);
        System.arraycopy(sealed, 0, out, nonce.length, sealed.length);
        return out;
    }

    static byte[] unseal(String purpose, byte[] sealed) throws Exception {
        return crypt(Cipher.DECRYPT_MODE, purpose, Arrays.copyOf(sealed, 12), Arrays.copyOfRange(sealed, 12, sealed.length));
    }

    static String name(String of) {
        final byte[] master = master();
        if (master == null) {
            return null;
        }
        final StringBuilder text = new StringBuilder(Sealed.START);
        for (byte b : Arrays.copyOf(key(master, "name " + of), 16)) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    public static byte[] wrap(byte[] data) throws Exception {
        if (!sealsSession()) {
            return data;
        }
        final byte[] sealed = seal("file", data), out = Arrays.copyOf(MARK, MARK.length + sealed.length);
        System.arraycopy(sealed, 0, out, MARK.length, sealed.length);
        return out;
    }

    private static boolean isWrapped(byte[] data) {
        return data.length > MARK.length && Arrays.equals(Arrays.copyOf(data, MARK.length), MARK);
    }

    public static byte[] unwrap(File file) throws Exception {
        final byte[] data = new byte[(int) file.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new FileInputStream(file))) {
            in.readFully(data);
        }
        return isWrapped(data) ? unseal("file", Arrays.copyOfRange(data, MARK.length, data.length)) : data;
    }

    public static void tidy() {
        final File files = ApplicationLoader.getFilesDirFixed();
        final List<File> own = new ArrayList<>();
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            own.add(new File(files, "news_translations_" + account + ".dat"));
        }
        own.add(org.telegram.ui.web.BrowserHistory.getHistoryFile());
        own.add(org.telegram.ui.web.WebMetadataCache.getCacheFile());
        for (File file : own) {
            final byte[] head = head(file, MARK.length);
            if (head == null || Arrays.equals(head, MARK) == sealsSession()) {
                continue;
            }
            final File copy = new File(file.getPath() + ".tmp");
            try {
                final byte[] data = wrap(unwrap(file));
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(copy)) {
                    out.write(data);
                    out.getFD().sync();
                }
                if (!copy.renameTo(file)) {
                    throw new IOException("the copy is not in place");
                }
            } catch (Exception e) {
                FileLog.e(e);
                copy.delete();
            }
        }
        final File[] left = files.listFiles((folder, name) -> name.endsWith(".jpg") && (name.startsWith("cthumb") || name.startsWith("icthumb") || name.startsWith("voip_icthumb")));
        if (left != null) {
            for (File file : left) {
                file.delete();
            }
        }
        final long recent = System.currentTimeMillis() - 10 * 60_000;
        for (File folder : new File[]{files, org.telegram.messenger.AndroidUtilities.getCacheDir()}) {
            final File[] spent = folder == null ? null : folder.listFiles((where, name) -> name.equals("camera_tmp.mp4") || name.equals("archive.mht") || name.startsWith("qr_code_") && name.endsWith(".png"));
            if (spent != null) {
                for (File file : spent) {
                    if (file.lastModified() < recent) {
                        file.delete();
                    }
                }
            }
        }
        if (quiet()) {
            try {
                final List<String> ids = new ArrayList<>();
                for (ShortcutInfoCompat shortcut : ShortcutManagerCompat.getShortcuts(ApplicationLoader.applicationContext, ShortcutManagerCompat.FLAG_MATCH_DYNAMIC | ShortcutManagerCompat.FLAG_MATCH_CACHED)) {
                    if (shortcut.getId().startsWith("ndid_") || shortcut.getId().startsWith("did3_")) {
                        ids.add(shortcut.getId());
                    }
                }
                if (!ids.isEmpty()) {
                    ShortcutManagerCompat.removeLongLivedShortcuts(ApplicationLoader.applicationContext, ids);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    public static void hideRecents(Activity activity) {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.setRecentsScreenshotEnabled(!quiet());
        }
    }

    public static boolean quiet() {
        return Box.wanted() && Box.hasPassword();
    }

    static String spec(byte[] master) {
        final StringBuilder text = new StringBuilder("x'");
        for (byte b : key(master, "database")) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.append("'").toString();
    }

    private static byte[] head(File file, int length) {
        final byte[] head = new byte[length];
        try (FileInputStream in = new FileInputStream(file)) {
            int read = 0;
            while (read < length) {
                final int n = in.read(head, read, length - read);
                if (n < 0) {
                    return null;
                }
                read += n;
            }
            return head;
        } catch (IOException e) {
            return null;
        }
    }

    static boolean isSealed(File file) {
        final byte[] head = head(file, PLAIN.length);
        return head != null && !Arrays.equals(head, PLAIN);
    }

    static boolean isSealedSession(File file) {
        final byte[] head = head(file, 4);
        return head != null && Integer.compareUnsigned(ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt(), SESSION_MARKER) >= 0;
    }

    public static byte[] databaseKey(String path) {
        final File file = new File(path);
        final byte[] key = (file.length() > 0 ? isSealed(file) : on()) ? master() : null;
        return key == null ? null : spec(key).getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] sessionKey() {
        final byte[] key = master();
        return key == null ? null : key(key, "session");
    }

    public static boolean sealsSession() {
        return master() != null && on();
    }

    public static boolean mustConvert(File file) {
        return file.length() > 0 && isSealed(file) != (on() && master() != null);
    }

    private static void run(SQLiteDatabase database, String sql) throws SQLiteException {
        database.executeFast(sql).stepThis().dispose();
    }

    private static List<String> column(SQLiteDatabase database, String sql) throws SQLiteException {
        final List<String> list = new ArrayList<>();
        final SQLiteCursor cursor = database.queryFinalized(sql);
        try {
            while (cursor.next()) {
                list.add(cursor.isNull(0) ? null : cursor.stringValue(0));
            }
        } finally {
            cursor.dispose();
        }
        return list;
    }

    private static String quoted(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static List<String> contents(SQLiteDatabase database, String schema) throws SQLiteException {
        final List<String> list = column(database, "SELECT type || ' ' || name || ' ' || coalesce(sql, '') FROM " + schema + ".sqlite_master WHERE name NOT LIKE 'sqlite!_%' ESCAPE '!' ORDER BY type, name");
        for (String table : column(database, "SELECT name FROM " + schema + ".sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite!_%' ESCAPE '!' ORDER BY name")) {
            list.add(table + " " + column(database, "SELECT count(*) FROM " + schema + "." + quoted(table)).get(0));
        }
        return list;
    }

    private static void delete(File file) {
        for (String end : new String[]{"", "-wal", "-shm", "-journal"}) {
            new File(file.getPath() + end).delete();
        }
    }

    private static void attach(SQLiteDatabase database, File file, String name, String key) throws SQLiteException {
        final SQLitePreparedStatement attach = database.executeFast("ATTACH DATABASE ? AS " + name + " KEY ?");
        attach.bindString(1, file.getPath());
        attach.bindString(2, key);
        attach.stepThis().dispose();
    }

    public static void attachOld(SQLiteDatabase database, File file) throws SQLiteException {
        final byte[] key = databaseKey(file.getPath());
        attach(database, file, "old", key == null ? "" : new String(key, StandardCharsets.US_ASCII));
    }

    public static void convert(File file) {
        final boolean seal = on();
        final File copy = new File(file.getPath() + ".vault");
        delete(copy);
        SQLiteDatabase database = null;
        try {
            final byte[] key = master();
            final long size = file.length() + new File(file.getPath() + "-wal").length();
            if (file.getParentFile().getUsableSpace() < size + size / 10 + SPARE_SPACE) {
                problem = NO_SPACE;
                return;
            }
            database = new SQLiteDatabase(file.getPath());
            if (!"delete".equals(column(database, "PRAGMA journal_mode = DELETE").get(0))) {
                throw new IOException("the database is busy");
            }
            attach(database, copy, "vault", seal ? spec(key) : "");
            run(database, "PRAGMA vault.journal_mode = OFF");
            run(database, "PRAGMA vault.synchronous = OFF");
            run(database, "SELECT sqlcipher_export('vault')");
            final int version = database.executeInt("PRAGMA user_version");
            run(database, "PRAGMA vault.user_version = " + version);
            final List<String> was = contents(database, "main");
            run(database, "DETACH DATABASE vault");
            database.close();
            database = null;
            if (isSealed(copy) != seal) {
                throw new IOException("the copy has the wrong form");
            }
            database = new SQLiteDatabase(copy.getPath());
            if (database.executeInt("PRAGMA user_version") != version || !was.equals(contents(database, "main"))) {
                throw new IOException("the copy differs");
            }
            database.close();
            database = null;
            try (RandomAccessFile out = new RandomAccessFile(copy, "rw")) {
                out.getFD().sync();
            }
            if (new File(file.getPath() + "-wal").length() > 0 || !copy.renameTo(file)) {
                throw new IOException("the copy is not in place");
            }
        } catch (Throwable e) {
            FileLog.e(e);
            problem = FAILED;
        } finally {
            if (database != null) {
                database.close();
            }
            delete(copy);
        }
    }

    public static void beforeUpdate(SQLiteDatabase database) throws SQLiteException {
        for (String view : column(database, "SELECT name FROM main.sqlite_master WHERE type = 'view' AND name LIKE '" + MIRROR + "%'")) {
            run(database, "DROP VIEW main." + quoted(view));
        }
    }

    public static boolean toMemory(int account, SQLiteDatabase database, String[][] indexes) {
        final String used = USED + account;
        final boolean first = !prefs().getBoolean(used, false);
        if (!memory()) {
            if (first) {
                return false;
            }
            prefs().edit().remove(used).commit();
            refresh(account);
            return true;
        }
        prefs().edit().putBoolean(used, true).commit();
        try {
            shadow(database, indexes, first);
        } catch (Throwable e) {
            FileLog.e(e);
            problem = FAILED;
            unshadow(database);
        }
        refresh(account);
        return true;
    }

    private static void refresh(int account) {
        synchronized (refresh) {
            refresh[account] = 3;
        }
    }

    public static boolean refreshes(int account, int folder) {
        synchronized (refresh) {
            final int bit = folder == 0 ? 1 : 2;
            final boolean yes = (refresh[account] & bit) != 0;
            refresh[account] &= ~bit;
            return yes;
        }
    }

    static void shadow(SQLiteDatabase database, String[][] indexes, boolean compact) throws SQLiteException {
        final List<String> tables = column(database, "SELECT name FROM main.sqlite_master WHERE type = 'table'");
        tables.retainAll(Arrays.asList(IN_MEMORY));
        database.beginTransaction();
        try {
            for (String table : tables) {
                final String kept = KEPT.get(table);
                run(database, "DELETE FROM main." + table + (kept == null ? "" : " WHERE NOT (" + kept + ")"));
            }
            for (String[] index : indexes) {
                for (int i = 1; i < index.length; i++) {
                    run(database, index[i]);
                }
            }
        } finally {
            database.commitTransaction();
        }
        if (compact) {
            try {
                run(database, "VACUUM");
            } catch (SQLiteException e) {
                FileLog.e(e);
            }
        }
        run(database, "PRAGMA wal_checkpoint(TRUNCATE)");
        for (String table : tables) {
            for (String sql : column(database, "SELECT sql FROM main.sqlite_master WHERE tbl_name = '" + table + "' AND type IN ('table', 'index') AND sql IS NOT NULL ORDER BY type DESC")) {
                run(database, temporary(sql));
            }
            if (KEPT.containsKey(table)) {
                run(database, "INSERT INTO temp." + table + " SELECT * FROM main." + table);
                mirror(database, table);
            }
        }
    }

    private static final Pattern CREATE = Pattern.compile("^CREATE\\s+(TABLE|INDEX|UNIQUE\\s+INDEX)\\s+", Pattern.CASE_INSENSITIVE);

    static String temporary(String sql) {
        final Matcher matcher = CREATE.matcher(sql);
        if (!matcher.find()) {
            throw new IllegalArgumentException(sql);
        }
        return sql.substring(0, matcher.end()) + "temp." + sql.substring(matcher.end());
    }

    private static String joined(List<String> names, String before, String between) {
        final StringBuilder text = new StringBuilder();
        for (String name : names) {
            text.append(text.length() == 0 ? "" : between).append(before).append(quoted(name));
        }
        return text.toString();
    }

    private static String same(List<String> names, String row) {
        final StringBuilder text = new StringBuilder();
        for (String name : names) {
            text.append(text.length() == 0 ? "" : " AND ").append(quoted(name)).append(" IS ").append(row).append(quoted(name));
        }
        return text.toString();
    }

    private static void mirror(SQLiteDatabase database, String table) throws SQLiteException {
        final List<String> columns = column(database, "SELECT name FROM pragma_table_info('" + table + "', 'main') ORDER BY cid");
        final List<String> primary = column(database, "SELECT name FROM pragma_table_info('" + table + "', 'main') WHERE pk > 0 ORDER BY pk");
        final String view = MIRROR + table;
        final String kept = KEPT.get(table);
        final String oldKept = kept.replaceAll("\\b(uid|did|mid)\\b", "OLD.$1"), newKept = kept.replaceAll("\\b(uid|did|mid)\\b", "NEW.$1");
        final String cut = "DELETE FROM " + view + " WHERE " + same(primary, "OLD.") + ";";
        final String put = "INSERT INTO " + view + " VALUES(" + joined(columns, "NEW.", ", ") + ");";
        run(database, "CREATE VIEW main." + view + " AS SELECT * FROM " + table);
        run(database, "CREATE TRIGGER main." + view + "_put INSTEAD OF INSERT ON " + view + " BEGIN REPLACE INTO " + table + " VALUES(" + joined(columns, "NEW.", ", ") + "); END");
        run(database, "CREATE TRIGGER main." + view + "_cut INSTEAD OF DELETE ON " + view + " BEGIN DELETE FROM " + table + " WHERE " + same(primary, "OLD.") + "; END");
        run(database, "CREATE TEMP TRIGGER " + view + "_insert AFTER INSERT ON " + table + " WHEN " + newKept + " BEGIN " + put + " END");
        run(database, "CREATE TEMP TRIGGER " + view + "_delete AFTER DELETE ON " + table + " WHEN " + oldKept + " BEGIN " + cut + " END");
        run(database, "CREATE TEMP TRIGGER " + view + "_update AFTER UPDATE ON " + table + " WHEN " + oldKept + " OR " + newKept
                + " BEGIN DELETE FROM " + view + " WHERE " + same(primary, "OLD.") + "; INSERT INTO " + view + " SELECT " + joined(columns, "NEW.", ", ") + " WHERE " + newKept + "; END");
    }

    private static void unshadow(SQLiteDatabase database) {
        for (String table : IN_MEMORY) {
            try {
                run(database, "DROP TABLE IF EXISTS temp." + table);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }
}
