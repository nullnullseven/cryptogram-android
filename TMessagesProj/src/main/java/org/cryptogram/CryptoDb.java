package org.cryptogram;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class CryptoDb extends SQLiteOpenHelper implements GroupCrypto.Store {

    private static final String ALIAS = "cryptogram_master", PROBE = "cryptogram_probe", LAYER = "keys", START = "cryptogram_", END = ".db", MASTER = "master", OWNER = "owner";
    private static final int PLAIN = 60;

    private final SecureRandom random = new SecureRandom();
    private final SecretKey master;
    private final boolean old;
    private final TreeSet<String> names = new TreeSet<>();
    private byte[] wrapped, naming, owner;
    private boolean broken;

    private static List<String> files(Context context) {
        final List<String> files = new ArrayList<>();
        for (String file : context.databaseList()) {
            if (file.startsWith(START) && file.endsWith(END)) {
                files.add(file);
            }
        }
        return files;
    }

    private static boolean isOld(String file) {
        return file.length() != START.length() + 32 + END.length();
    }

    static synchronized CryptoDb open(Context context, long userId) throws Exception {
        if (Box.isClosed()) {
            throw new IllegalStateException("the box is closed");
        }
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(ALIAS)) {
            List<String> old = files(context);
            if (!old.isEmpty() && !isGone(keyStore, ALIAS)) {
                throw new IllegalStateException("Keystore does not answer properly, trying again later");
            }
            for (String file : old) {
                context.deleteDatabase(file);
            }
            generate(ALIAS);
        }
        final SecretKey wrap = (SecretKey) keyStore.getKey(ALIAS, null);
        final String before = START + userId + END;
        final List<String> files = files(context);
        CryptoDb found = null;
        Exception failed = null;
        for (String file : files) {
            if (isOld(file)) {
                continue;
            }
            CryptoDb db = null;
            try {
                db = new CryptoDb(context, file, wrap, false);
                db.owner = db.raw(OWNER);
                if (db.owner == null) {
                    db.close();
                    context.deleteDatabase(file);
                } else if (found == null && ByteBuffer.wrap(db.unseal(OWNER, db.owner)).getLong() == userId) {
                    db.load();
                    found = db;
                } else {
                    db.close();
                }
            } catch (Exception e) {
                failed = e;
                if (db != null) {
                    db.close();
                }
            }
        }
        if (found == null) {
            if (failed != null) {
                throw failed;
            }
            found = create(context, userId, wrap, files.contains(before) ? before : null);
        }
        if (files.contains(before)) {
            context.deleteDatabase(before);
        }
        return found;
    }

    private static CryptoDb create(Context context, long userId, SecretKey wrap, String before) throws Exception {
        final byte[] id = new byte[16];
        new SecureRandom().nextBytes(id);
        final StringBuilder file = new StringBuilder(START);
        for (byte b : id) {
            file.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        final CryptoDb db = new CryptoDb(context, file.append(END).toString(), wrap, false);
        try {
            if (before != null) {
                db.move(new CryptoDb(context, before, wrap, true));
            }
            db.owner = db.seal(OWNER, ByteBuffer.allocate(8).putLong(userId).array());
            db.write(OWNER, db.owner);
            return db;
        } catch (Throwable e) {
            db.close();
            context.deleteDatabase(file.toString());
            throw e;
        }
    }

    private void move(CryptoDb from) throws Exception {
        try {
            final List<String> all = new ArrayList<>();
            try (Cursor c = from.getReadableDatabase().rawQuery("SELECT k FROM kv WHERE k <> ?", new String[]{MASTER})) {
                while (c.moveToNext()) {
                    all.add(c.getString(0));
                }
            }
            final List<String> moved = new ArrayList<>();
            transaction(() -> {
                for (String key : all) {
                    final byte[] value = from.get(key);
                    if (value != null) {
                        put(key, value);
                        moved.add(key);
                    }
                }
            });
            load();
            if (names.size() != moved.size()) {
                throw new IllegalStateException("the copy differs");
            }
            for (String key : moved) {
                if (!Arrays.equals(from.get(key), get(key))) {
                    throw new IllegalStateException("the copy differs");
                }
            }
        } finally {
            from.close();
        }
    }

    private static void generate(String alias) throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        generator.generateKey();
    }

    static boolean isGone(KeyStore keyStore, String alias) throws Exception {
        generate(PROBE);
        boolean works = keyStore.containsAlias(PROBE);
        boolean gone = !keyStore.containsAlias(alias);
        works &= keyStore.containsAlias(PROBE);
        keyStore.deleteEntry(PROBE);
        return works && gone;
    }

    private CryptoDb(Context context, String name, SecretKey wrap, boolean old) throws Exception {
        super(context, name, null, old ? 1 : 2);
        this.old = old;
        wrapped = raw(MASTER);
        byte[] key;
        if (wrapped == null) {
            key = new byte[32];
            random.nextBytes(key);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrap);
            byte[] sealed = cipher.doFinal(key);
            byte[] iv = cipher.getIV();
            byte[] value = Arrays.copyOf(iv, 12 + sealed.length);
            System.arraycopy(sealed, 0, value, 12, sealed.length);
            if (Box.active()) {
                value = Box.seal(LAYER, value);
            }
            write(MASTER, value);
            wrapped = value;
        } else {
            byte[] value = wrapped.length > PLAIN ? Box.open(LAYER, wrapped) : wrapped;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrap, new GCMParameterSpec(128, value, 0, 12));
            key = cipher.doFinal(value, 12, value.length - 12);
        }
        master = new SecretKeySpec(key, "AES");
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        naming = mac.doFinal("names".getBytes(StandardCharsets.US_ASCII));
    }

    private CryptoDb(Context context, String name) {
        super(context, name, null, isOld(name) ? 1 : 2);
        old = isOld(name);
        master = null;
    }

    static boolean layer(Context context, boolean on) {
        boolean fine = true;
        for (String file : files(context)) {
            final CryptoDb db = new CryptoDb(context, file);
            try {
                db.relayer(on);
            } catch (Throwable e) {
                org.telegram.messenger.FileLog.e(e);
                fine = false;
            } finally {
                db.close();
            }
        }
        return fine;
    }

    private void relayer(boolean on) throws Exception {
        byte[] value = raw(MASTER);
        if (value == null || value.length > PLAIN == on) {
            return;
        }
        byte[] result = on ? Box.seal(LAYER, value) : Box.open(LAYER, value);
        try (Cursor c = getWritableDatabase().rawQuery("PRAGMA secure_delete = ON", null)) {
            c.moveToFirst();
        }
        write(MASTER, result);
        if (!Arrays.equals(raw(MASTER), result)) {
            throw new IllegalStateException("the key is not saved");
        }
        compact();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(old ? "CREATE TABLE kv (k TEXT PRIMARY KEY, v BLOB NOT NULL) WITHOUT ROWID" : "CREATE TABLE kv (k TEXT PRIMARY KEY, n BLOB, v BLOB NOT NULL) WITHOUT ROWID");
        if (wrapped != null) {
            db.execSQL("REPLACE INTO kv (k, v) VALUES (?, ?)", new Object[]{MASTER, wrapped});
        }
        if (owner != null) {
            db.execSQL("REPLACE INTO kv (k, v) VALUES (?, ?)", new Object[]{OWNER, owner});
        }
        synchronized (names) {
            names.clear();
        }
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}

    private byte[] raw(String key) {
        try (Cursor c = getWritableDatabase().rawQuery("SELECT v FROM kv WHERE k = ?", new String[]{key})) {
            return c.moveToFirst() ? c.getBlob(0) : null;
        }
    }

    private void write(String key, byte[] value) {
        getWritableDatabase().execSQL("REPLACE INTO kv (k, v) VALUES (?, ?)", new Object[]{key, value});
    }

    private byte[] seal(String key, byte[] value) throws Exception {
        final byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, master, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
        final byte[] out = Arrays.copyOf(nonce, 12 + cipher.getOutputSize(value.length));
        cipher.doFinal(value, 0, value.length, out, 12);
        return out;
    }

    private byte[] unseal(String key, byte[] value) throws Exception {
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(128, value, 0, 12));
        cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(value, 12, value.length - 12);
    }

    private String place(String key) {
        if (old) {
            return key;
        }
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(naming, "HmacSHA256"));
            final byte[] hash = mac.doFinal(key.getBytes(StandardCharsets.UTF_8));
            final StringBuilder text = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                text.append(Character.forDigit(hash[i] >> 4 & 15, 16)).append(Character.forDigit(hash[i] & 15, 16));
            }
            return text.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void load() throws Exception {
        final TreeSet<String> found = new TreeSet<>();
        try (Cursor c = getWritableDatabase().rawQuery("SELECT n FROM kv WHERE n IS NOT NULL", null)) {
            while (c.moveToNext()) {
                found.add(new String(unseal("name", c.getBlob(0)), StandardCharsets.UTF_8));
            }
        }
        synchronized (names) {
            names.clear();
            names.addAll(found);
        }
    }

    @Override
    public byte[] get(String key) {
        byte[] value = raw(place(key));
        if (value == null) {
            return null;
        }
        try {
            return unseal(key, value);
        } catch (javax.crypto.AEADBadTagException e) {
            org.telegram.messenger.FileLog.e(e);
            return null;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void put(String key, byte[] value) {
        try {
            getWritableDatabase().execSQL("REPLACE INTO kv (k, n, v) VALUES (?, ?, ?)", new Object[]{place(key), seal("name", key.getBytes(StandardCharsets.UTF_8)), seal(key, value)});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        synchronized (names) {
            names.add(key);
        }
    }

    @Override
    public void delete(String key) {
        getWritableDatabase().execSQL("DELETE FROM kv WHERE k = ?", new Object[]{place(key)});
        synchronized (names) {
            names.remove(key);
        }
    }

    @Override
    public List<String> keys(String prefix) {
        synchronized (names) {
            return new ArrayList<>(names.subSet(prefix, prefix + "\uffff"));
        }
    }

    @Override
    public void compact() {
        try {
            getWritableDatabase().execSQL("VACUUM");
        } catch (Exception e) {
            org.telegram.messenger.FileLog.e(e);
        }
    }

    @Override
    public void transaction(Runnable action) {
        SQLiteDatabase db = getWritableDatabase();
        boolean done = false;
        db.beginTransaction();
        try {
            action.run();
            db.setTransactionSuccessful();
            done = true;
        } finally {
            broken |= !done;
            try {
                db.endTransaction();
            } catch (RuntimeException e) {
                broken = true;
                throw e;
            } finally {
                if (broken && !db.inTransaction()) {
                    broken = false;
                    try {
                        load();
                    } catch (Exception e) {
                        org.telegram.messenger.FileLog.e(e);
                    }
                }
            }
        }
    }
}
