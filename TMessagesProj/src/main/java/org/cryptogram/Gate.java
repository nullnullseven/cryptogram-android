package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.KeyguardManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsService;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.ui.LaunchActivity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class Gate {

    private static final int ID = 7402;
    private static final String CHANNEL = "cryptogram_closed", CHECK = "org.cryptogram.gate.CHECK";
    private static final long CALL_PAUSE = 5 * 60_000L;

    private static volatile boolean closed;
    private static Runnable start;
    private static boolean told, watching;
    private static long since;

    private Gate() {}

    public static boolean isClosed() {
        return closed;
    }

    public static boolean holds(Runnable start) {
        if (!Box.supported() || !Box.exists()) {
            return false;
        }
        if (!Box.hasPassword()) {
            for (int i = 0; i < 3; i++) {
                if (Box.open(null) == Box.OPEN) {
                    Box.settle();
                    return false;
                }
                SystemClock.sleep(200);
            }
        }
        Gate.start = start;
        closed = true;
        return true;
    }

    interface Opened {
        void done(int state);
    }

    static void open(String password, Opened opened) {
        new Thread(() -> {
            final int state = Box.open(password);
            if (state == Box.OPEN) {
                Box.settle();
            }
            ui(() -> {
                if (state == Box.OPEN) {
                    enter();
                }
                opened.done(state);
            });
        }).start();
    }

    static void cancel() {
        if (closed && Box.isFresh()) {
            Box.leave();
            if (!Box.exists()) {
                enter();
            }
        }
    }

    private static void enter() {
        if (!closed) {
            return;
        }
        closed = false;
        Hidden.load();
        start.run();
        start = null;
        try {
            SharedConfig.loadConfig();
            if (SharedConfig.passcodeHash.length() > 0) {
                SharedConfig.appLocked = true;
                SharedConfig.saveConfig();
            }
            ApplicationLoader.applicationContext.getSystemService(NotificationManager.class).cancel(ID);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        watch();
    }

    private static void ui(Runnable action) {
        new Handler(Looper.getMainLooper()).post(action);
    }

    static void watch() {
        if (watching || closed || !Box.hasPassword()) {
            return;
        }
        watching = true;
        final IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(CHECK);
        ContextCompat.registerReceiver(ApplicationLoader.applicationContext, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    onEvent(intent.getAction());
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private static void onEvent(String action) {
        final long idle = Box.wanted() && Box.hasPassword() ? Box.idle() * 60_000L : 0, now = SystemClock.elapsedRealtime();
        if (Intent.ACTION_SCREEN_OFF.equals(action)) {
            if (since == 0) {
                since = now;
                if (idle > 0) {
                    remind(now + idle);
                }
            }
            return;
        }
        if (since != 0 && idle > 0 && now - since >= idle) {
            if (VoIPService.getSharedInstance() == null) {
                close();
                return;
            }
            if (CHECK.equals(action)) {
                remind(now + CALL_PAUSE);
            }
        }
        if (Intent.ACTION_USER_PRESENT.equals(action) || Intent.ACTION_SCREEN_ON.equals(action) && !isLocked()) {
            since = 0;
            alarms().cancel(check());
        } else if (since != 0 && idle > 0 && now - since < idle) {
            remind(since + idle);
        }
    }

    private static boolean isLocked() {
        return ApplicationLoader.applicationContext.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    private static AlarmManager alarms() {
        return (AlarmManager) ApplicationLoader.applicationContext.getSystemService(Context.ALARM_SERVICE);
    }

    private static PendingIntent check() {
        final Context context = ApplicationLoader.applicationContext;
        return PendingIntent.getBroadcast(context, ID, new Intent(CHECK).setPackage(context.getPackageName()), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void remind(long when) {
        alarms().setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, check());
    }

    private static void close() {
        final Context context = ApplicationLoader.applicationContext;
        try {
            context.getSystemService(NotificationManager.class).cancelAll();
            for (ActivityManager.AppTask task : ((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE)).getAppTasks()) {
                task.finishAndRemoveTask();
            }
            context.stopService(new Intent(context, NotificationsService.class));
            tell();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        new Thread(() -> {
            try {
                final CountDownLatch written = new CountDownLatch(UserConfig.MAX_ACCOUNT_COUNT);
                for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                    if (UserConfig.getInstance(account).isClientActivated()) {
                        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(written::countDown);
                    } else {
                        written.countDown();
                    }
                }
                Thread.sleep(500);
                written.await(3, TimeUnit.SECONDS);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            Process.killProcess(Process.myPid());
        }).start();
    }

    private static void tell() {
        if (told) {
            return;
        }
        told = true;
        try {
            final Context context = ApplicationLoader.applicationContext;
            final NotificationManager manager = context.getSystemService(NotificationManager.class);
            final NotificationChannel channel = new NotificationChannel(CHANNEL, t("box.channel"), NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
            final Intent open = new Intent(context, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            final Notification notification = new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(t("box.closed"))
                    .setContentText(t("box.closedText"))
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(t("box.closedText")))
                    .setContentIntent(PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE))
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setShowWhen(false)
                    .build();
            manager.notify(ID, notification);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static final class QuietReceiver extends BroadcastReceiver {
        private final boolean tells;

        public QuietReceiver() {
            this(false);
        }

        QuietReceiver(boolean tells) {
            this.tells = tells;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (tells && closed) {
                tell();
            }
        }
    }

    public static final class QuietService extends Service {
        private final boolean tells;

        public QuietService() {
            this(false);
        }

        QuietService(boolean tells) {
            this.tells = tells;
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            if (tells && closed) {
                tell();
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }
}
