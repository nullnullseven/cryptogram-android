package org.cryptogram;

import android.os.Build;
import android.webkit.WebSettings;

import androidx.webkit.UserAgentMetadata;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLRPC;

/**
 * What the app calls itself outside: a common phone in place of the real one.
 * Only for things that leave the phone. Everything that adapts to the hardware (camera, codecs,
 * notifications, keyboard) must go on reading {@link Build}.
 */
public final class Device {

    private Device() {}

    public static final String MANUFACTURER = "samsung";
    public static final String MODEL = model(Build.VERSION.SDK_INT);

    /** The Android version is told as it is, so the model has to be one that really got this version. */
    static String model(int sdk) {
        if (sdk >= 34) return "SM-S921B"; // Galaxy S24, from Android 14
        if (sdk >= 30) return "SM-A525F"; // Galaxy A52, Android 11 to 14
        if (sdk >= 26) return "SM-G960F"; // Galaxy S9, Android 8 to 10
        return "SM-G930F"; // Galaxy S7, Android 6 to 8
    }

    /**
     * The server hears the model only when the version of the app differs from the last one it was told.
     * This number never leaves the phone; raise it whenever the models above change.
     */
    public static int initVersion(int buildVersion) {
        return buildVersion + 1_000_000_000;
    }

    /**
     * The list of devices on this phone does not single the app out. Only what is drawn here:
     * the name itself comes from the server by api_id, and other devices go on seeing the real one.
     */
    public static String appName(TLRPC.TL_authorization session) {
        return session.api_id == BuildVars.APP_ID ? "Telegram Android" : session.app_name;
    }

    /** Plain downloads carry the system agent, and the model is in it. Called once, before any network. */
    public static void maskHttpAgent() {
        try {
            System.setProperty("http.agent", httpAgent());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static String httpAgent() {
        return "Dalvik/2.1.0 (Linux; U; Android " + Build.VERSION.RELEASE + "; " + MODEL + ")";
    }

    /** For every WebView with the standard agent: pages see the model in the agent string or in client hints. */
    public static void mask(WebSettings settings) {
        WebTraces.used();
        try {
            final String agent = settings.getUserAgentString();
            final String masked = maskAgent(agent, Build.MODEL, MODEL);
            if (masked != null && !masked.equals(agent)) {
                settings.setUserAgentString(masked);
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                WebSettingsCompat.setUserAgentMetadata(settings,
                    new UserAgentMetadata.Builder(WebSettingsCompat.getUserAgentMetadata(settings)).setModel(MODEL).build());
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, java.util.Collections.emptySet());
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static String maskAgent(String agent, String real, String shown) {
        if (agent == null || real == null || real.isEmpty()) {
            return agent;
        }
        return agent.replaceAll("; " + java.util.regex.Pattern.quote(real) + "(?: Build/[^;)]*)?(?=[;)])", "; " + shown);
    }
}
