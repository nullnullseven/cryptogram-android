package org.cryptogram;

import static org.cryptogram.Lang.t;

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
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.TypefaceSpan;
import org.telegram.ui.Components.URLSpanReplacement;
import org.telegram.ui.LaunchActivity;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Nothing opens by a link until the user has seen where it really leads. Main thread only. */
public final class Links {

    private Links() {}

    /** One "yes" is enough for the whole way of a link: an article is first looked up on the server, then opened. */
    private static final long CONFIRMED_FOR = 60_000;

    private static String confirmed;
    private static long confirmedAt;
    private static AlertDialog shown;

    /** The text of the last link that was pressed, and where it leads. */
    private static String pressedText, pressedKey;

    /** Has this link to be shown to the user first? A false one always, even if the question is switched off. */
    public static boolean asks(String url) {
        return !Duress.isActive() && (Extras.confirmLinks() || url != null && falseText(CleanLinks.clean(Uri.parse(url))) != null);
    }

    /** A link in a text is being pressed: remember what the text says. Only a {@link URLSpanReplacement} may lead elsewhere. */
    public static void pressed(Object span) {
        final URLSpanReplacement link = span instanceof URLSpanReplacement ? (URLSpanReplacement) span : null;
        pressed(link == null ? null : link.cryptogramText, link == null ? null : link.getURL());
    }

    /**
     * What a reader sees at a link: its words, and if there is no address in them, also what is joined to them.
     * Otherwise a link on "google" with a plain ".com" after it would promise nothing.
     */
    public static String around(CharSequence text, int start, int end) {
        if (text == null || start < 0 || end > text.length() || start >= end) {
            return null;
        }
        final String own = text.subSequence(start, Math.min(end, start + 1000)).toString();
        if (!TextLinks.find(clean(own)).isEmpty() || NAME.matcher(clean(own)).find()) {
            return own;
        }
        final int from = start, to = end;
        while (start > 0 && from - start < 100 && !Character.isWhitespace(text.charAt(start - 1))) {
            start--;
        }
        while (end < text.length() && end - to < 100 && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        return text.subSequence(start, Math.min(end, from + 1000)).toString();
    }

    private static String clean(String text) {
        return text.replaceAll("[\\u00AD\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]", "");
    }

    public static void pressed(String text, String url) {
        pressedText = text;
        pressedKey = url == null ? null : key(CleanLinks.clean(Uri.parse(url)));
    }

    /** The address in the text of the pressed link if the link leads somewhere else, otherwise null. */
    private static String falseText(Uri uri) {
        final String key = pressedKey == null ? null : key(CleanLinks.clean(uri));
        return key != null && key.equals(pressedKey) ? claimed(pressedText, key) : null;
    }

    private static final Pattern NAME = Pattern.compile("(?<![\\p{L}\\p{N}_@./])@([A-Za-z][A-Za-z0-9_]{3,31})(?![\\p{L}\\p{N}_])");

    /** A text without any address promises nothing. A name may lead to a page of the same person elsewhere, but not to another chat. */
    static String claimed(String text, String url) {
        if (text == null || url == null) {
            return null;
        }
        text = clean(text);
        final String[] target = place(url);
        String first = null;
        for (TextLinks.Link link : TextLinks.find(text)) {
            if (same(place(link.url), target)) {
                return null;
            }
            first = first == null ? text.substring(link.start, link.end) : first;
        }
        if (target[0].equals("t.me")) {
            for (Matcher m = NAME.matcher(text); m.find(); ) {
                if (same(new String[]{"t.me", m.group(1).toLowerCase(Locale.ROOT)}, target)) {
                    return null;
                }
                first = first == null ? m.group() : first;
            }
        }
        return first == null || first.length() <= 100 ? first : first.substring(0, 100) + "…";
    }

    private static boolean same(String[] text, String[] target) {
        if (text[0].equals("t.me") || target[0].equals("t.me")) {
            return text[0].equals(target[0]) && (text[1].isEmpty() || text[1].equals(target[1]));
        }
        return text[0].equals(target[0]) || text[0].endsWith("." + target[0]) || target[0].endsWith("." + text[0]);
    }

    /** The site; for Telegram "t.me" and whose link it is. */
    private static String[] place(String url) {
        final String low = url.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (low.startsWith("tg:")) {
            final Matcher name = Pattern.compile("[?&](domain|invite)=([^&#]*)").matcher(low);
            return new String[]{"t.me", !name.find() ? "" : name.group(1).equals("invite") ? "+" + name.group(2) : name.group(2)};
        }
        final int scheme = low.indexOf("://");
        String rest = scheme >= 0 ? low.substring(scheme + 3) : low, path = "";
        for (int i = 0; i < rest.length(); i++) {
            if ("/?#".indexOf(rest.charAt(i)) >= 0) {
                path = rest.substring(i);
                rest = rest.substring(0, i);
                break;
            }
        }
        String host = rest.substring(rest.lastIndexOf('@') + 1).replaceAll(":[0-9]*$", "").replaceAll("^www\\.|\\.$", "");
        try {
            host = java.net.IDN.toUnicode(host).toLowerCase(Locale.ROOT);
        } catch (Exception ignore) {
            // stays as it is written
        }
        for (String own : new String[]{"t.me", "telegram.me", "telegram.dog"}) {
            if (host.endsWith("." + own)) {
                return new String[]{"t.me", host.substring(0, host.length() - own.length() - 1)};
            }
            if (host.equals(own)) {
                final String[] parts = path.replaceFirst("^/+(s/+|joinchat/+(?=.))?", path.matches("/+joinchat/+.+") ? "+" : "").split("[/?#]", 2);
                return new String[]{"t.me", parts[0].startsWith("%2b") ? "+" + parts[0].substring(3) : parts[0]};
            }
        }
        return new String[]{host, ""};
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
        if (uri == null || Duress.isActive()) {
            return false;
        }
        final String falseText = falseText(uri);
        if (falseText == null && !Extras.confirmLinks()) {
            return false;
        }
        final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (scheme.equals("tel") || scheme.equals("mailto") || "https".equals(scheme) && "telegram.org".equalsIgnoreCase(uri.getEncodedAuthority())) {
            return false; // the dialer and the mail ask themselves; Telegram's own help
        }
        if (SharedConfig.appLocked) {
            return true; // an answer that came too late: nothing opens behind the lock and no question lies over it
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
            if (on.isFinishing() || SharedConfig.appLocked || shown != null && shown.isShowing()) {
                return;
            }
            final AlertDialog.Builder builder = new AlertDialog.Builder(on);
            builder.setTitle(t("link.title"));
            builder.setMessage(describe(key, falseText));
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
    private static CharSequence describe(String url, String falseText) {
        String where = null, warning = null;
        try {
            where = telegram(url);
            if (where == null) {
                final Uri uri = Uri.parse(url.contains(":") ? url : "https://" + url);
                final String host = uri.getHost() == null ? null : Browser.IDN_toUnicode(uri.getHost()).toLowerCase(Locale.ROOT);
                where = host == null ? t("link.app") : t("link.site", host);
                final String authority = uri.getEncodedAuthority();
                if (host != null && host.contains("xn--")) {
                    warning = t("link.letters");
                } else if (authority != null && authority.contains("@") || url.indexOf('\\') >= 0) {
                    warning = t("link.confusing");
                } else if ("http".equalsIgnoreCase(uri.getScheme()) && url.contains(":")) {
                    warning = t("link.http");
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
        if (falseText != null) {
            text.append("\n\n⚠️ ").append(t("link.other", falseText));
        }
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
                return t("link.invite");
            }
            if (action.equals("proxy") || action.equals("socks") || action.equals("webproxy")) {
                return t("link.proxy");
            }
            if (action.equals("login") || action.equals("passport") || action.equals("oauth")) {
                return t("link.login");
            }
        }
        if (name == null || !name.matches("[A-Za-z0-9_]{3,}") || action != null && action.matches("share|msg|boost|contact|call|confirmphone|setlanguage|giftcode|invoice|addstickers|addemoji|addtheme|addlist|bg|nft|iv")) {
            return t("link.inside");
        }
        if (second || uri.getQueryParameter("startapp") != null || uri.getQueryParameter("startattach") != null) {
            return t("link.miniApp", name);
        }
        if (uri.getQueryParameter("start") != null || uri.getQueryParameter("startgroup") != null || name.toLowerCase(Locale.US).endsWith("bot")) {
            return t("link.bot", name);
        }
        return t("link.chat", name);
    }
}
