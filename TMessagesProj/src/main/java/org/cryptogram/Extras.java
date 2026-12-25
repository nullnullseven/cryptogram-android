package org.cryptogram;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;

/** Small settings of Cryptogram that have nothing to do with the encryption. */
public final class Extras {

    private Extras() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_extras", Activity.MODE_PRIVATE);
    }

    /** Stars under posts are sent without a name unless the user has chosen otherwise for that very post. */
    public static boolean anonymousStars() {
        return prefs().getBoolean("anonymous_stars", true);
    }

    public static void setAnonymousStars(boolean value) {
        prefs().edit().putBoolean("anonymous_stars", value).apply();
    }
}
