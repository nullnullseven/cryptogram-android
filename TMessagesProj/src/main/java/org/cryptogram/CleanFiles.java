package org.cryptogram;

import static org.cryptogram.Lang.t;

import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;

import java.io.File;

public final class CleanFiles {

    private static final String START = "clean_";

    private CleanFiles() {}

    public static String mark() {
        return Extras.cleanFiles() ? "_clean" : "";
    }

    public static String clean(String path) {
        if (path == null || !Extras.cleanFiles()) {
            return path;
        }
        final File from = new File(path);
        if (isClean(from) || !from.isFile()) {
            return path;
        }
        File to = null;
        try {
            final String name = from.getName();
            final int dot = name.lastIndexOf('.');
            final String end = dot > 0 && name.length() - dot <= 6 ? name.substring(dot) : "";
            to = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), START + Long.toHexString(Utilities.random.nextLong()) + end);
            if (Traces.clean(from, to) == Traces.CLEANED) {
                return to.getPath();
            }
            to.delete();
            return path;
        } catch (Throwable e) {
            FileLog.e(e);
            if (to != null) {
                to.delete();
            }
            Groups.toast(t("send.traces"));
            return null;
        }
    }

    static boolean isClean(File file) {
        return file.getName().startsWith(START) && file.getParentFile() != null && file.getParentFile().equals(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE));
    }
}
