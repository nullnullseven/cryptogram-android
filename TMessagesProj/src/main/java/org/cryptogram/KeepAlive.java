package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationsService;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;

/**
 * Notifications on a phone without Google services: nobody wakes the app there, so it has to stay connected itself.
 * Android lets it only with a permanent notification; Telegram's own service has none and is stopped within a minute.
 * With Google services it is off unless the user turns on "Keep-Alive Service".
 */
public final class KeepAlive {

    private KeepAlive() {}

    private static final int ID = 7401;
    private static final String CHANNEL = "keep_alive", WAKE = "org.telegram.keepalive.WAKE";
    /** A connection lost while the phone slept is noticed only when it wakes up. */
    private static final long WAKE_EVERY = 10 * 60_000L;

    private static volatile boolean running;
    private static BroadcastReceiver receiver;
    private static PowerManager.WakeLock wakeLock;

    // ---- settings: one for the whole app, as Telegram reads them ----

    public static boolean serviceOn() {
        final SharedPreferences prefs = MessagesController.getGlobalNotificationsSettings();
        return prefs.contains("pushService") ? prefs.getBoolean("pushService", true) : !ApplicationLoader.getPushProvider().hasServices()
                // the services are there (or microG pretends to be them), but have refused to register the app
                || TextUtils.isEmpty(SharedConfig.pushString) && "__FIREBASE_FAILED__".equals(SharedConfig.pushStringStatus);
    }

    public static boolean connectionOn() {
        final SharedPreferences prefs = MessagesController.getGlobalNotificationsSettings();
        return prefs.contains("pushConnection") ? prefs.getBoolean("pushConnection", true)
                : serviceOn() || MessagesController.getMainSettings(UserConfig.selectedAccount).getBoolean("backgroundConnection", false);
    }

    public static void setService(boolean on) {
        final SharedPreferences.Editor editor = MessagesController.getGlobalNotificationsSettings().edit().putBoolean("pushService", on);
        if (on) {
            editor.putBoolean("pushConnection", true); // the service is of no use without it
        }
        editor.commit();
        applyConnection();
        start();
        if (on) {
            askBattery(LaunchActivity.getSafeLastFragment());
        }
    }

    public static void setConnection(boolean on) {
        MessagesController.getGlobalNotificationsSettings().edit().putBoolean("pushConnection", on).commit();
        applyConnection();
    }

    private static void applyConnection() {
        final boolean on = connectionOn();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.isValidAccount(a)) {
                ConnectionsManager.getInstance(a).setPushConnectionEnabled(on);
            }
        }
    }

    /** Google services gave no address for notifications. */
    public static void onPushFailed() {
        AndroidUtilities.runOnUIThread(() -> {
            applyConnection();
            start();
        });
    }

    // ---- the service ----

    private static boolean loggedIn() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig.getInstance(a).loadConfig();
            if (UserConfig.isValidAccount(a)) {
                return true;
            }
        }
        return false;
    }

    /** At the start of the app, after the phone is switched on, after a change of settings, and when the list of chats opens. */
    public static void start() {
        final Context context = ApplicationLoader.applicationContext;
        final Intent intent = new Intent(context, NotificationsService.class);
        try {
            if (!serviceOn() || !loggedIn()) {
                context.stopService(intent);
            } else if (!running) {
                ContextCompat.startForegroundService(context, intent);
            }
        } catch (Throwable e) {
            FileLog.e(e); // Android forbids it from the background: the next opening of the app will do it
        }
    }

    /** First thing in the service: Android gives it only a few seconds. */
    public static void onServiceCreated(Service service) {
        try {
            final Notification notification = notification(service);
            if (Build.VERSION.SDK_INT >= 34) {
                service.startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                service.startForeground(ID, notification);
            }
            running = true;
        } catch (Throwable e) {
            FileLog.e(e);
            service.stopSelf();
            return;
        }
        try {
            if (receiver == null) {
                receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        wake();
                    }
                };
                ContextCompat.registerReceiver(ApplicationLoader.applicationContext, receiver, new IntentFilter(WAKE), ContextCompat.RECEIVER_NOT_EXPORTED);
            }
            scheduleWake();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static void onServiceDestroyed() {
        running = false;
        try {
            ((AlarmManager) ApplicationLoader.applicationContext.getSystemService(Context.ALARM_SERVICE)).cancel(wakeIntent());
            if (receiver != null) {
                ApplicationLoader.applicationContext.unregisterReceiver(receiver);
                receiver = null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static PendingIntent wakeIntent() {
        final Context context = ApplicationLoader.applicationContext;
        return PendingIntent.getBroadcast(context, ID, new Intent(WAKE).setPackage(context.getPackageName()), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void scheduleWake() {
        ((AlarmManager) ApplicationLoader.applicationContext.getSystemService(Context.ALARM_SERVICE))
                .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + WAKE_EVERY, wakeIntent());
    }

    private static void wake() {
        try {
            if (!running) {
                return;
            }
            scheduleWake();
            if (wakeLock == null) {
                wakeLock = ((PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "telegram:keep_alive");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire(15_000);
            if (!connectionOn()) {
                return;
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.isValidAccount(a)) {
                    ConnectionsManager.getInstance(a).resumeNetworkMaybe();
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Says nothing about Cryptogram: it is seen with the spare passcode too. */
    private static Notification notification(Context context) {
        if (Build.VERSION.SDK_INT >= 26) {
            final NotificationChannel channel = new NotificationChannel(CHANNEL, LocaleController.getString(R.string.NotificationsService), NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
        final Intent open = new Intent(context, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        return new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(t("keep.waiting"))
                .setContentIntent(PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setShowWhen(false)
                .setOngoing(true)
                .build();
    }

    // ---- my own messages ----

    /** Written by the user from another account on this phone: to this account it is an incoming message, but not news to the user. */
    public static boolean isMine(int account, TLRPC.Message message) {
        if (message == null || message.from_id == null || message.from_id.user_id == 0) {
            return false;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a != account && UserConfig.getInstance(a).isClientActivated() && UserConfig.getInstance(a).getClientUserId() == message.from_id.user_id) {
                return true;
            }
        }
        return false;
    }

    public static void removeMine(int account, ArrayList<MessageObject> messages) {
        if (messages != null) {
            messages.removeIf(message -> message != null && isMine(account, message.messageOwner));
        }
    }

    // ---- battery ----

    private static final Runnable ask = () -> {
        final SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_extras", Context.MODE_PRIVATE);
        final BaseFragment screen = prefs.getBoolean("battery_asked", false) || !serviceOn() ? null : BackupHints.screen(false);
        if (screen != null && askBattery(screen)) {
            prefs.edit().putBoolean("battery_asked", true).apply();
        }
    };

    /** The list of chats is on the screen. */
    static void onList() {
        start();
        AndroidUtilities.cancelRunOnUIThread(ask);
        AndroidUtilities.runOnUIThread(ask, 3000);
    }

    /** While the phone lies still, Android cuts off the network even from a permanent service unless the user allows it. */
    private static boolean askBattery(BaseFragment screen) {
        final Context context = ApplicationLoader.applicationContext;
        if (screen == null || screen.getParentActivity() == null || Duress.covered()
                || ((PowerManager) context.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(context.getPackageName())) {
            return false;
        }
        return screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(t("keep.title"))
                .setMessage(t("keep.text"))
                .setPositiveButton(LocaleController.getString(R.string.Continue), (d, w) -> {
                    try {
                        screen.getParentActivity().startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.getPackageName())));
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                })
                .setNegativeButton(t("hint.later"), null)
                .create()) != null;
    }
}
