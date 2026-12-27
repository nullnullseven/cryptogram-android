package org.cryptogram;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Keys and decrypted texts of one Telegram account. Every value is encrypted; the key to them is itself wrapped by
 * a key inside Android Keystore that cannot leave the phone, so a copied or backed up file is useless elsewhere.
 */
final class CryptoDb extends SQLiteOpenHelper implements GroupCrypto.Store {

    private static final String ALIAS = "cryptogram_master", PROBE = "cryptogram_probe";

    private final SecureRandom random = new SecureRandom();
    private final SecretKey master;
    /** the same key as it lies in the database */
    private byte[] wrapped;

    static CryptoDb open(Context context, long userId) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        String name = "cryptogram_" + userId + ".db";
        if (!keyStore.containsAlias(ALIAS)) {
            List<String> old = new ArrayList<>();
            for (String file : context.databaseList()) {
                if (file.startsWith("cryptogram_") && file.endsWith(".db")) {
                    old.add(file);
                }
            }
            if (!old.isEmpty() && !isGone(keyStore)) {
                throw new IllegalStateException("Keystore does not answer properly, trying again later");
            }
            // a database without its Keystore key (restored from a backup of another phone) can never be read
            for (String file : old) {
                context.deleteDatabase(file);
            }
            generate(ALIAS);
        }
        return new CryptoDb(context, name, (SecretKey) keyStore.getKey(ALIAS, null));
    }

    private static void generate(String alias) throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        generator.generateKey();
    }

    /**
     * Android says "there is no such key" after any error inside Keystore too, and a mistake here would cost all keys and texts.
     * So Keystore first has to show that it works: it must make another key and find it.
     */
    private static boolean isGone(KeyStore keyStore) throws Exception {
        generate(PROBE);
        boolean works = keyStore.containsAlias(PROBE);
        boolean gone = !keyStore.containsAlias(ALIAS);
        works &= keyStore.containsAlias(PROBE);
        keyStore.deleteEntry(PROBE);
        return works && gone;
    }

    private CryptoDb(Context context, String name, SecretKey wrap) throws Exception {
        super(context, name, null, 1);
        wrapped = raw("master");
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
            write("master", value);
            wrapped = value;
        } else {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrap, new GCMParameterSpec(128, wrapped, 0, 12));
            key = cipher.doFinal(wrapped, 12, wrapped.length - 12);
        }
        master = new SecretKeySpec(key, "AES");
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v BLOB NOT NULL) WITHOUT ROWID");
        if (wrapped != null) {
            // Android has deleted a damaged file while the app is running: without its key everything written from now on would be lost at the next start
            db.execSQL("REPLACE INTO kv VALUES (?, ?)", new Object[]{"master", wrapped});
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
        getWritableDatabase().execSQL("REPLACE INTO kv VALUES (?, ?)", new Object[]{key, value});
    }

    @Override
    public byte[] get(String key) {
        byte[] value = raw(key);
        if (value == null) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(128, value, 0, 12));
            // the name is authenticated too: values cannot be swapped inside the file
            cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(value, 12, value.length - 12);
        } catch (javax.crypto.AEADBadTagException e) {
            // this one value is damaged and will never be read; it must not stop everything else, above all the backup
            org.telegram.messenger.FileLog.e(e);
            return null;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void put(String key, byte[] value) {
        try {
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, master, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
            byte[] out = Arrays.copyOf(nonce, 12 + cipher.getOutputSize(value.length));
            cipher.doFinal(value, 0, value.length, out, 12);
            write(key, out);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void delete(String key) {
        getWritableDatabase().execSQL("DELETE FROM kv WHERE k = ?", new Object[]{key});
    }

    @Override
    public List<String> keys(String prefix) {
        List<String> result = new ArrayList<>();
        try (Cursor c = getWritableDatabase().rawQuery("SELECT k FROM kv WHERE k >= ? AND k < ?", new String[]{prefix, prefix + "\uffff"})) {
            while (c.moveToNext()) {
                result.add(c.getString(0));
            }
        }
        return result;
    }

    @Override
    public void compact() {
        try {
            getWritableDatabase().execSQL("VACUUM");
        } catch (Exception e) {
            // the texts are deleted anyway, the file just stays bigger for a while
            org.telegram.messenger.FileLog.e(e);
        }
    }

    @Override
    public void transaction(Runnable action) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            action.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }
}
