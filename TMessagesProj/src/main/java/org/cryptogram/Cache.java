package org.cryptogram;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class Cache {

    static final int NEVER = 0, SPARE = 1, LOCK = 2;

    private static final String WHEN = "cache_wipe";
    private static final String LOCAL = String.valueOf(Integer.MIN_VALUE);
    private static final long FRESH = 10 * 60_000L, SHARED = 86400_000L;
    private static final int[] DIRS = {
            FileLoader.MEDIA_DIR_IMAGE, FileLoader.MEDIA_DIR_AUDIO, FileLoader.MEDIA_DIR_VIDEO, FileLoader.MEDIA_DIR_DOCUMENT,
            FileLoader.MEDIA_DIR_CACHE, FileLoader.MEDIA_DIR_FILES, FileLoader.MEDIA_DIR_STORIES,
    };

    private Cache() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_extras", Activity.MODE_PRIVATE);
    }

    static void settle() {
        final SharedPreferences old = ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_vault", Activity.MODE_PRIVATE);
        if (old.contains(WHEN) && prefs().edit().putInt(WHEN, old.getInt(WHEN, NEVER)).commit()) {
            old.edit().remove(WHEN).commit();
        }
    }

    static int when() {
        return prefs().getInt(WHEN, NEVER);
    }

    static void setWhen(int value) {
        prefs().edit().putInt(WHEN, value).commit();
    }

    static void onLock() {
        Utilities.globalQueue.postRunnable(Vault::tidy);
        final boolean all = when() == LOCK;
        Utilities.cacheClearQueue.postRunnable(() -> {
            Media.wipe();
            if (all) {
                wipe();
            }
            AndroidUtilities.runOnUIThread(() -> refresh(all));
        });
    }

    static void onSpare() {
        if (when() != NEVER) {
            now(null);
        }
    }

    static void now(Runnable done) {
        Utilities.cacheClearQueue.postRunnable(() -> {
            Media.wipe();
            wipe();
            AndroidUtilities.runOnUIThread(() -> {
                refresh(true);
                if (done != null) {
                    done.run();
                }
            });
        });
    }

    private static void wipe() {
        try {
            final Set<String> busy = new HashSet<>();
            for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                if (UserConfig.getInstance(account).isClientActivated()) {
                    busy.addAll(FileLoader.getInstance(account).cryptogramUploads());
                }
            }
            final Set<File> folders = new HashSet<>();
            for (int type : DIRS) {
                final File folder = FileLoader.checkDirectory(type);
                if (folder != null && folders.add(folder)) {
                    clean(folder, busy, System.currentTimeMillis(), false);
                }
            }
            for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                if (UserConfig.getInstance(account).isClientActivated()) {
                    FileLoader.getInstance(account).clearFilePaths();
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void clean(File folder, Collection<String> busy, long now, boolean shared) {
        final File[] files = folder.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                if (!"drafts".equals(file.getName())) {
                    clean(file, busy, now, shared || "sharing".equals(file.getName()));
                }
            } else if (!needed(file, busy, now, shared)) {
                file.delete();
            }
        }
    }

    private static boolean needed(File file, Collection<String> busy, long now, boolean shared) {
        final String name = file.getName().toLowerCase(Locale.US);
        if (name.equals(".nomedia") || name.contains(LOCAL) || busy.contains(file.getAbsolutePath())) {
            return true;
        }
        final long age = Math.abs(now - file.lastModified());
        final boolean loading = name.contains(".temp") || name.endsWith(".tmp") || name.endsWith(".pt") || name.endsWith(".preload") || name.contains(".iv");
        return shared && age < SHARED || loading && age < FRESH;
    }

    private static void refresh(boolean all) {
        if (all) {
            ImageLoader.getInstance().clearMemory();
        }
        final LaunchActivity screen = LaunchActivity.instance;
        if (screen == null) {
            return;
        }
        for (INavigationLayout layout : new INavigationLayout[]{screen.getActionBarLayout(), screen.getLayersActionBarLayout(), screen.getRightActionBarLayout()}) {
            for (BaseFragment fragment : layout == null ? Collections.<BaseFragment>emptyList() : new ArrayList<>(layout.getFragmentStack())) {
                if (fragment instanceof ChatActivity) {
                    for (MessageObject message : new ArrayList<>(((ChatActivity) fragment).messages)) {
                        if (all || Media.docOf(message.getDocument()) != null || message.messageOwner instanceof Media.Shown) {
                            message.checkMediaExistance();
                        }
                    }
                    ((ChatActivity) fragment).updateVisibleRows();
                }
            }
        }
    }
}
