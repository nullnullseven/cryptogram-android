package org.cryptogram;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class Box {

    static final int OPEN = 0, WRONG = 1, SILENT = 2, LOST = 3, NO_MEMORY = 4;

    private static final String KEY = "box", FRESH = "box_new", OFF = "box_off", IDLE = "box_idle", ALIAS = "cryptogram_box_";
    private static final int VERSION = 1, PASSWORD = 1, CHIP = 2;
    private static final int SALT = 6, NONCE = 22, SEALED = 34, LENGTH = 82, LAYER = 28;

    private static final SecureRandom random = new SecureRandom();
    private static volatile byte[] root;
    private static volatile boolean failed;

    private Box() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_vault", Activity.MODE_PRIVATE);
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= 28;
    }

    static boolean hasChip() {
        return supported() && ApplicationLoader.applicationContext.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
    }

    static boolean exists() {
        return prefs().contains(KEY);
    }

    static boolean isFresh() {
        return prefs().getBoolean(FRESH, false);
    }

    static boolean isLeaving() {
        return prefs().getBoolean(OFF, false);
    }

    static boolean isClosed() {
        return exists() && root == null && exists() && root == null;
    }

    static boolean active() {
        return exists() && !isFresh() && !isLeaving();
    }

    static boolean wanted() {
        return exists() && !isLeaving();
    }

    static boolean needsRestart() {
        return exists() && (isFresh() || isLeaving());
    }

    static boolean failed() {
        return failed;
    }

    private static byte[] blob() {
        final String saved = prefs().getString(KEY, null);
        final byte[] blob = saved == null ? null : Base64.decode(saved, Base64.NO_WRAP);
        if (blob == null || blob.length != LENGTH || blob[0] != VERSION) {
            throw new IllegalStateException("the box is damaged");
        }
        return blob;
    }

    private static boolean has(int flag) {
        try {
            return exists() && (blob()[1] & flag) != 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean hasPassword() {
        return has(PASSWORD);
    }

    static boolean inChip() {
        return has(CHIP);
    }

    static int idle() {
        return prefs().getInt(IDLE, 0);
    }

    static void setIdle(int minutes) {
        prefs().edit().putInt(IDLE, minutes).commit();
    }

    private static KeyStore keyStore() throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        return keyStore;
    }

    private static String alias(byte[] blob) {
        return ALIAS + ByteBuffer.wrap(blob).getInt(2);
    }

    private static byte[] mac(Key key, byte[]... parts) throws Exception {
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key);
        for (byte[] part : parts) {
            mac.update(part);
        }
        return mac.doFinal();
    }

    private static byte[] stretched(String password, byte[] blob) {
        return password == null ? new byte[32] : Backup.stretch(password, Arrays.copyOfRange(blob, SALT, NONCE));
    }

    private static byte[] crypt(int mode, byte[] stretched, byte[] blob, byte[] data) throws Exception {
        final Key phone = keyStore().getKey(alias(blob), null);
        if (phone == null) {
            throw new IllegalStateException("no key in the phone");
        }
        final byte[] head = Arrays.copyOf(blob, NONCE);
        final byte[] key = mac(new SecretKeySpec(stretched, "HmacSHA256"), mac(phone, head, stretched));
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, blob, NONCE, SEALED - NONCE));
        cipher.updateAAD(head);
        return cipher.doFinal(data);
    }

    private static byte[] unwrap(byte[] stretched, byte[] blob) throws Exception {
        return crypt(Cipher.DECRYPT_MODE, stretched, blob, Arrays.copyOfRange(blob, SEALED, LENGTH));
    }

    static int open(String password) {
        final byte[] blob;
        try {
            blob = blob();
        } catch (RuntimeException e) {
            FileLog.e(e);
            return LOST;
        }
        final boolean asks = (blob[1] & PASSWORD) != 0;
        if (asks && password == null) {
            return WRONG;
        }
        try {
            final byte[] key = unwrap(stretched(asks ? password : null, blob), blob);
            root = key;
            dropOthers(alias(blob));
            return OPEN;
        } catch (AEADBadTagException e) {
            return asks ? WRONG : SILENT;
        } catch (OutOfMemoryError e) {
            return NO_MEMORY;
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                return CryptoDb.isGone(keyStore(), alias(blob)) ? LOST : SILENT;
            } catch (Throwable again) {
                return SILENT;
            }
        }
    }

    static boolean check(String password) {
        try {
            final byte[] blob = blob();
            return MessageDigest.isEqual(unwrap(stretched(password, blob), blob), root);
        } catch (AEADBadTagException e) {
            return false;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    static synchronized void create(String password, boolean chip) throws Exception {
        final boolean first = !exists();
        if (!first && root == null) {
            throw new IllegalStateException("the box is closed");
        }
        final byte[] key = first ? new byte[32] : root;
        if (first) {
            random.nextBytes(key);
        }
        final KeyStore keyStore = keyStore();
        byte[] blob = new byte[SEALED];
        do {
            random.nextBytes(blob);
            blob[0] = VERSION;
            blob[1] = (byte) ((password == null ? 0 : PASSWORD) | (chip ? CHIP : 0));
        } while (keyStore.containsAlias(alias(blob)));
        final String old = prefs().getString(KEY, null);
        try {
            generate(alias(blob), chip);
            final byte[] stretched = stretched(password, blob);
            final byte[] sealed = crypt(Cipher.ENCRYPT_MODE, stretched, blob, key);
            blob = Arrays.copyOf(blob, LENGTH);
            System.arraycopy(sealed, 0, blob, SEALED, sealed.length);
            for (int i = 0; i < 3; i++) {
                if (!Arrays.equals(unwrap(stretched, blob), key)) {
                    throw new IOException("the box does not open");
                }
            }
        } catch (Throwable e) {
            try {
                keyStore.deleteEntry(alias(blob));
            } catch (Throwable again) {
                FileLog.e(again);
            }
            throw e;
        }
        final SharedPreferences.Editor editor = prefs().edit().putString(KEY, Base64.encodeToString(blob, Base64.NO_WRAP)).remove(OFF);
        if (first) {
            editor.putBoolean(FRESH, true);
        }
        root = key;
        if (!editor.commit()) {
            if (first) {
                prefs().edit().remove(KEY).remove(FRESH).commit();
                root = null;
            } else {
                prefs().edit().putString(KEY, old).commit();
            }
            throw new IOException("the box is not saved");
        }
        dropOthers(alias(blob));
    }

    private static void generate(String alias, boolean chip) throws Exception {
        final KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore");
        final KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setKeySize(256);
        if (chip) {
            spec.setIsStrongBoxBacked(true);
        }
        generator.init(spec.build());
        generator.generateKey();
    }

    private static void dropOthers(String kept) {
        try {
            final KeyStore keyStore = keyStore();
            final ArrayList<String> aliases = Collections.list(keyStore.aliases());
            for (String alias : aliases) {
                if (alias.startsWith(ALIAS) && !alias.equals(kept)) {
                    keyStore.deleteEntry(alias);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static synchronized void leave() {
        if (isFresh()) {
            drop();
        } else {
            prefs().edit().putBoolean(OFF, true).commit();
        }
    }

    private static boolean drop() {
        if (!prefs().edit().remove(KEY).remove(FRESH).remove(OFF).remove(IDLE).commit()) {
            return false;
        }
        root = null;
        dropOthers("");
        return true;
    }

    static synchronized void settle() {
        if (!exists() || root == null) {
            return;
        }
        final boolean on = !isLeaving();
        if (on && isFresh() && !prefs().edit().remove(FRESH).commit()) {
            failed = true;
            return;
        }
        final boolean vault = Vault.layer(on), keys = CryptoDb.layer(ApplicationLoader.applicationContext, on);
        failed = !vault || !keys || !on && !drop();
    }

    private static byte[] layerKey(String purpose) throws Exception {
        final byte[] key = root;
        if (key == null) {
            throw new IllegalStateException("the box is closed");
        }
        return mac(new SecretKeySpec(key, "HmacSHA256"), purpose.getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] seal(String purpose, byte[] data) throws Exception {
        final byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(layerKey(purpose), "AES"), new GCMParameterSpec(128, nonce));
        final byte[] sealed = cipher.doFinal(data), out = Arrays.copyOf(nonce, nonce.length + sealed.length);
        System.arraycopy(sealed, 0, out, nonce.length, sealed.length);
        if (out.length != data.length + LAYER || !Arrays.equals(open(purpose, out), data)) {
            throw new IOException("the layer does not open");
        }
        return out;
    }

    static byte[] open(String purpose, byte[] sealed) throws Exception {
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(layerKey(purpose), "AES"), new GCMParameterSpec(128, sealed, 0, 12));
        return cipher.doFinal(sealed, 12, sealed.length - 12);
    }
}
