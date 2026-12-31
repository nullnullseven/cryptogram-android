package org.cryptogram;

import android.os.Build;
import android.webkit.WebSettings;

import androidx.webkit.UserAgentMetadata;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;

import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLRPC;

public final class Device {

    private Device() {}

    public static final String MANUFACTURER = "samsung";
    public static final String MODEL = model(Build.VERSION.SDK_INT);

    static String model(int sdk) {
        if (sdk >= 34) return "SM-S921B";
        if (sdk >= 30) return "SM-A525F";
        if (sdk >= 26) return "SM-G960F";
        return "SM-G930F";
    }

    public static String language(String locale) {
        final String code = locale.replace('_', '-').toLowerCase(java.util.Locale.ROOT);
        return code.startsWith("pt-br") ? "pt-br" : code.split("-", 2)[0];
    }

    public static int initVersion(int buildVersion) {
        return buildVersion + 1_000_000_000;
    }

    public static String appName(TLRPC.TL_authorization session) {
        return session.api_id == BuildVars.APP_ID && !BuildConfig.OWN_NAME ? "Telegram Android" : session.app_name;
    }

    public static String shownName(TLRPC.TL_authorization session) {
        return Duress.isActive() && (session.flags & 1) != 0 ? realName(Build.MANUFACTURER, Build.MODEL) : session.device_model;
    }

    static String realName(String maker, String model) {
        maker = maker == null || Build.UNKNOWN.equals(maker) ? "" : maker.trim();
        model = model == null || Build.UNKNOWN.equals(model) ? "" : model.trim();
        if (model.isEmpty()) {
            return maker.isEmpty() ? "Android" : capital(maker);
        }
        return maker.isEmpty() || model.regionMatches(true, 0, maker, 0, maker.length()) ? capital(model) : capital(maker) + " " + model;
    }

    private static String capital(String text) {
        return text.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + text.substring(1);
    }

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
