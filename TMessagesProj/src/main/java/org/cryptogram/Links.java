package org.cryptogram;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.TypefaceSpan;
import org.telegram.ui.LaunchActivity;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;

/** Nothing opens by a link until the user has seen where it really leads. Main thread only. */
public final class Links {

    private Links() {}

    /** One "yes" is enough for the whole way of a link: an article is first looked up on the server, then opened. */
    private static final long CONFIRMED_FOR = 60_000;

    private static String confirmed;
    private static long confirmedAt;
    private static AlertDialog shown;

    public static boolean enabled() {
        return Extras.confirmLinks() && !Duress.isActive();
    }

    /** The user has already agreed to this very link. */
    public static void allow(String url) {
        confirmed = key(Uri.parse(url));
        confirmedAt = SystemClock.elapsedRealtime();
    }

    private static String key(Uri uri) {
        return Browser.withoutWebAuthTokens(uri).toString();
    }

    /** True if the link has to wait: open is run after the user agrees. */
    public static boolean hold(Context context, Uri uri, Runnable open) {
        if (uri == null || !enabled()) {
            return false;
        }
        final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (scheme.equals("tel") || scheme.equals("mailto") || "https".equals(scheme) && "telegram.org".equalsIgnoreCase(uri.getEncodedAuthority())) {
            return false; // the dialer and the mail ask themselves; Telegram's own help
        }
        final String key = key(uri);
        if (key.equals(confirmed) && SystemClock.elapsedRealtime() - confirmedAt < CONFIRMED_FOR) {
            return false;
        }
        Activity activity = AndroidUtilities.findActivity(context);
        if (activity == null || activity.isFinishing()) {
            activity = LaunchActivity.instance;
        }
        if (activity == null || activity.isFinishing()) {
            return false; // no screen to ask on
        }
        final Activity on = activity;
        AndroidUtilities.runOnUIThread(() -> {
            if (on.isFinishing() || shown != null && shown.isShowing()) {
                return;
            }
            final AlertDialog.Builder builder = new AlertDialog.Builder(on);
            builder.setTitle("Открыть ссылку?");
            builder.setMessage(describe(key));
            builder.setPositiveButton(LocaleController.getString(R.string.Open), (dialog, which) -> {
                confirmed = key;
                confirmedAt = SystemClock.elapsedRealtime();
                open.run();
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            try {
                shown = builder.show();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
        return true;
    }

    /** In bold where it leads, below the whole address, then what is wrong with it. */
    private static CharSequence describe(String url) {
        String where = null, warning = null;
        try {
            where = telegram(url);
            if (where == null) {
                final Uri uri = Uri.parse(url.contains(":") ? url : "https://" + url);
                final String host = uri.getHost() == null ? null : Browser.IDN_toUnicode(uri.getHost()).toLowerCase(Locale.ROOT);
                where = host == null ? "Другое приложение" : "Сайт " + host;
                final String authority = uri.getEncodedAuthority();
                if (host != null && host.contains("xn--")) {
                    warning = "Осторожно: в адресе необычные буквы. Так подделывают известные сайты.";
                } else if (authority != null && authority.contains("@") || url.indexOf('\\') >= 0) {
                    warning = "Осторожно: адрес составлен так, чтобы запутать. Настоящий сайт указан сверху.";
                } else if ("http".equalsIgnoreCase(uri.getScheme()) && url.contains(":")) {
                    warning = "Соединение с этим сайтом не защищено.";
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        final SpannableStringBuilder text = new SpannableStringBuilder();
        if (where != null) {
            text.append(where);
            text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.append("\n\n");
        }
        // letters that turn the text around would show another address
        String address = String.valueOf(Browser.formatUrlForDisplay(url, true)).replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\s]", " ");
        if (address.length() > 300) {
            address = address.substring(0, 300) + "…";
        }
        text.append(address);
        if (warning != null) {
            text.append("\n\n").append(warning);
        }
        return text;
    }

    /** What a link inside Telegram does, null if it is not one. */
    private static String telegram(String url) {
        Uri uri = Uri.parse(url);
        String name = null, action = null;
        boolean second = false;
        if ("tg".equalsIgnoreCase(uri.getScheme())) {
            uri = Uri.parse(url.replaceFirst("^[tT][gG]:/*", "tg://"));
            action = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
            if (action.equals("resolve")) {
                name = uri.getQueryParameter("domain");
                second = uri.getQueryParameter("appname") != null;
            }
        } else {
            if (uri.getScheme() == null) {
                uri = Uri.parse("https://" + url);
            }
            if (!Browser.isInternalUri(uri, null)) {
                return null;
            }
            final String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
            final List<String> path = uri.getPathSegments();
            final Matcher prefix = LaunchActivity.PREFIX_T_ME_PATTERN.matcher(host);
            if (prefix.find()) {
                name = prefix.group(1);
                second = !path.isEmpty() && !path.get(0).matches("\\d+");
            } else if (host.equals("t.me") || host.equals("telegram.me") || host.equals("telegram.dog")) {
                action = path.isEmpty() ? "" : path.get(0).toLowerCase(Locale.US);
                if (path.size() < 2 || path.get(1).matches("\\d+")) {
                    name = path.isEmpty() ? null : path.get(0);
                } else if (path.size() == 2 && path.get(0).toLowerCase(Locale.US).endsWith("bot")) {
                    name = path.get(0);
                    second = true;
                }
            }
        }
        if (action != null) {
            if (action.startsWith("+") || action.equals("joinchat") || action.equals("join")) {
                return "Приглашение в закрытый чат или канал";
            }
            if (action.equals("proxy") || action.equals("socks") || action.equals("webproxy")) {
                return "Предложение подключить чужой прокси";
            }
            if (action.equals("login") || action.equals("passport") || action.equals("oauth")) {
                return "Вход или передача данных аккаунта";
            }
        }
        if (name == null || !name.matches("[A-Za-z0-9_]{3,}") || action != null && action.matches("share|msg|boost|contact|call|confirmphone|setlanguage|giftcode|invoice|addstickers|addemoji|addtheme|addlist|bg|nft|iv")) {
            return "Раздел внутри Telegram";
        }
        if (second || uri.getQueryParameter("startapp") != null || uri.getQueryParameter("startattach") != null) {
            return "Мини-приложение бота @" + name;
        }
        if (uri.getQueryParameter("start") != null || uri.getQueryParameter("startgroup") != null || name.toLowerCase(Locale.US).endsWith("bot")) {
            return "Бот @" + name;
        }
        return "Чат, канал или бот @" + name;
    }
}
