package org.cryptogram;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * A WireGuard or AmneziaWG tunnel for Telegram alone, without the VPN of the phone. The engine (jni/cryptogram-tunnel)
 * opens a door on 127.0.0.1 with a password that is new every time; Telegram takes it for a SOCKS5 proxy.
 *
 * While it is on, Telegram is given this door and nothing else, also when the tunnel does not work or its config cannot
 * be read: then the door leads nowhere, and Telegram waits instead of connecting directly.
 * The config has a key in it: it is kept encrypted with a key of Android Keystore. The spare passcode hides the screen,
 * but the tunnel goes on working. It survives a logout, as Telegram's own proxies do.
 */
public final class Tunnel {

    private static final String ALIAS = "cryptogram_tunnel", ON = "on", CONFIG = "config", V6 = "v6";
    private static final int NOWHERE = 9; // nobody listens there, and no app may
    private static final long AGAIN = 10, LONGEST = 600, NUDGE = 60_000;
    static final int MAX = 64 << 10;

    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread thread = new Thread(r, "cryptogramTunnel");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile boolean on = prefs().getBoolean(ON, false);
    private static Boolean loaded;
    private static int port;
    private static String user = "none", pass = "none";
    private static ConnectivityManager.NetworkCallback watcher;
    private static volatile int turn; // the number of the current start: what belongs to an earlier one is dropped
    private static volatile boolean up;
    private static volatile String trouble;
    private static volatile long nudged;
    private static ScheduledFuture<?> again; // worker only
    private static long pause = AGAIN; // worker only

    private Tunnel() {}

    private static native String nCheck(String config);
    private static native int nOpen(String user, String pass);
    private static native String nUp(String config);
    private static native String nRefresh();
    private static native long nAge();
    private static native void nShut();

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_tunnel", Activity.MODE_PRIVATE);
    }

    // ---- what Telegram asks ----

    /** Telegram must not connect in any other way. */
    public static boolean isOn() {
        return on;
    }

    /** Gives this account the door instead of any proxy. */
    public static synchronized void route(int account) {
        if (on) {
            start();
            ConnectionsManager.native_setProxySettings(account, "127.0.0.1", port != 0 ? port : NOWHERE, user, pass, "");
        }
    }

    public static void routeAll() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            route(a);
        }
    }

    /** Which addresses the tunnel itself has, whatever the phone has. */
    public static boolean onlyV6() {
        return prefs().getBoolean(V6, false);
    }

    /** Under the spare passcode nothing may speak of a proxy that is not in the settings. */
    public static int shownState(int state) {
        return state == ConnectionsManager.ConnectionStateConnectingToProxy && on && Duress.isActive() ? ConnectionsManager.ConnectionStateConnecting : state;
    }

    // ---- the engine ----

    /** The engine is built for modern phones only. */
    public static boolean isAvailable() {
        return on || new File(ApplicationLoader.applicationContext.getApplicationInfo().nativeLibraryDir, "libcryptogramtunnel.so").exists();
    }

    private static synchronized boolean load() {
        if (loaded == null) {
            try {
                System.loadLibrary("cryptogramtunnel");
                loaded = true;
            } catch (Throwable e) {
                FileLog.e(e);
                loaded = false;
            }
        }
        return loaded;
    }

    private static String random() {
        final byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.NO_WRAP | Base64.URL_SAFE);
    }

    /** The door opens at once, the tunnel behind it is put up in the background. */
    private static synchronized void start() {
        if (port != 0 || !load()) {
            return;
        }
        final String newUser = random(), newPass = random();
        final int opened = nOpen(newUser, newPass);
        if (opened <= 0) {
            return;
        }
        port = opened;
        user = newUser;
        pass = newPass;
        up = false;
        trouble = null;
        final int mine = ++turn;
        worker.execute(() -> work(mine));
        watch(mine);
    }

    private static synchronized void stop() {
        turn++;
        if (watcher != null) {
            try {
                manager().unregisterNetworkCallback(watcher);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            watcher = null;
        }
        if (port != 0) {
            port = 0;
            nShut();
        }
        user = pass = "none";
        up = false;
        trouble = null;
    }

    /** Worker only: puts the tunnel up, or tells a working one about another network. */
    private static void work(int mine) {
        if (mine != turn) {
            return;
        }
        if (again != null) {
            again.cancel(false); // one waiting attempt at most
            again = null;
        }
        String result;
        if (up) {
            result = nRefresh();
        } else {
            final String config = read();
            result = config == null ? "unreadable|" : nUp(config);
        }
        if (mine != turn) {
            return;
        }
        if (result != null && result.isEmpty()) {
            up = true;
            trouble = null;
            pause = AGAIN;
            return;
        }
        trouble = result == null ? "refused|" : result;
        // no internet yet, or Keystore is not ready after a restart: both pass
        again = worker.schedule(() -> work(mine), pause, TimeUnit.SECONDS);
        pause = Math.min(pause * 2, LONGEST);
    }

    private static ConnectivityManager manager() {
        return (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    private static void watch(int mine) {
        final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            private Network last;

            @Override
            public void onAvailable(Network network) {
                if (!network.equals(last)) {
                    last = network;
                    worker.schedule(() -> {
                        pause = AGAIN;
                        work(mine);
                    }, 700, TimeUnit.MILLISECONDS);
                }
            }

            @Override
            public void onLost(Network network) {
                last = null;
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                manager().registerDefaultNetworkCallback(callback);
            } else {
                manager().registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback);
            }
            watcher = callback;
        } catch (Throwable e) {
            FileLog.e(e); // then only nudge() helps
        }
    }

    /** Telegram has not been answering for a while: the server at home may have another address now. */
    static void nudge() {
        final long now = SystemClock.elapsedRealtime();
        if (!on || now - nudged < NUDGE) {
            return;
        }
        nudged = now;
        if (port == 0) {
            routeAll(); // the door did not open the first time
        } else {
            final int mine = turn;
            worker.execute(() -> work(mine));
        }
    }

    // ---- the screen ----

    static boolean hasConfig() {
        return prefs().contains(CONFIG);
    }

    /** null: works or is on its way. */
    static String trouble() {
        return on && port == 0 ? "refused|" : trouble;
    }

    /** Seconds since the server answered, -1: it has not. */
    static long age() {
        return up && load() ? nAge() : -1;
    }

    /** "ok|awg or wg|4 or 6|server:port", or what is wrong with it. */
    static String check(String config) {
        if (config == null || config.length() > MAX) {
            return "format|";
        }
        final String result = load() ? nCheck(config) : null;
        return result == null ? "refused|" : result;
    }

    /** About the config that is kept; null: it cannot be read. */
    static String about() {
        final String config = read();
        return config == null ? null : check(config);
    }

    /** Returns what is wrong or null. A tunnel that is on goes over to the new config. */
    static String save(String config) {
        final String result = check(config);
        if (!result.startsWith("ok|")) {
            return result;
        }
        try {
            if (!prefs().edit().putString(CONFIG, seal(config)).putBoolean(V6, "6".equals(result.split("\\|")[2])).commit()) {
                return "refused|";
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return "refused|";
        }
        if (on) {
            stop();
            apply();
        }
        return null;
    }

    static void setOn(boolean value) {
        if (value == on || value && !hasConfig()) {
            return;
        }
        // on disk first: the app may be killed at any moment and has to wake up with the same answer
        if (!prefs().edit().putBoolean(ON, value).commit()) {
            return;
        }
        on = value;
        apply();
        if (!value) {
            stop();
        }
    }

    static void remove() {
        setOn(false);
        if (on) {
            return;
        }
        prefs().edit().clear().commit();
        try {
            final KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            store.deleteEntry(ALIAS);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void apply() {
        SharedConfig.loadProxyList();
        ConnectionsManager.setProxySettings(SharedConfig.isProxyEnabled(), SharedConfig.currentProxy == null ? null : SharedConfig.currentProxy.settings);
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() || a == UserConfig.selectedAccount) {
                ConnectionsManager.getInstance(a).checkConnection();
            }
        }
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    // ---- the config on the phone ----

    private static SecretKey key(boolean make) throws Exception {
        final KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (make) {
            // a new key for every config: the old one is of no use any more
            final KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build());
            return generator.generateKey();
        }
        return (SecretKey) store.getKey(ALIAS, null);
    }

    private static String seal(String config) throws Exception {
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        final byte[] sealed = cipher.doFinal(config.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + "|" + Base64.encodeToString(sealed, Base64.NO_WRAP);
    }

    private static String read() {
        try {
            final String[] parts = prefs().getString(CONFIG, "").split("\\|");
            final SecretKey key = key(false);
            if (parts.length != 2 || key == null) {
                return null;
            }
            final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }
}
