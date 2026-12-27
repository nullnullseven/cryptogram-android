package org.cryptogram;

import android.content.ClipData;
import android.net.Uri;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.widget.EditText;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;

/** The idea and most of the names are from Mercurygram (GPL). */
public final class CleanLinks {

    private static final String[] EVERYWHERE = {
            "utm_", "mtm_", "matomo_", "hsa_", "vero_", "oly_", "pk_campaign", "pk_kwd", "pk_source", "pk_medium",
            "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "gad_source", "gad_campaignid", "srsltid",
            "fbclid", "igsh", "igshid", "msclkid", "twclid", "ttclid", "yclid", "ysclid", "_openstat", "li_fat_id", "rdt_cid", "erid",
            "mc_cid", "mc_eid", "mkt_tok", "_hsenc", "_hsmi", "__hssc", "__hstc", "__hsfp", "wickedid", "_ga", "_gl"
    };

    private static final String[][] SITES = {
            {"youtube.com youtu.be", "si", "pp", "feature"},
            {"spotify.com", "si"},
            {"twitter.com x.com", "s", "t", "ref_src", "ref_url"},
            {"facebook.com fb.watch", "__tn__", "__cft__", "mibextid", "rdid"},
            {"tiktok.com", "_r", "_t", "is_from_webapp", "sender_device", "sender_web_id", "share_app_id", "share_link_id", "share_item_id", "tt_from", "u_code"},
            {"reddit.com", "share_id", "rdt"},
            {"linkedin.com", "trk", "trkInfo", "midToken", "midSig", "eBP"},
            {"aliexpress.com", "algo_pvid", "algo_expid", "pdp_npi"},
            {"amazon.com amazon.de amazon.co.uk amazon.fr amazon.it amazon.es amazon.nl amazon.pl amazon.com.tr", "pd_rd_", "pf_rd_", "ref_", "ascsubtag"},
    };

    private static final String[] TELEGRAM = {"t.me", "telegram.me", "telegram.dog", "telegram.org"};

    private CleanLinks() {
    }

    public static Uri clean(Uri uri) {
        if (uri == null || !Extras.cleanLinks()) {
            return uri;
        }
        final String link = uri.toString(), cleaned = strip(link);
        return cleaned.equals(link) ? uri : Uri.parse(cleaned);
    }

    public static CharSequence cleanText(CharSequence text) {
        if (TextUtils.isEmpty(text) || !Extras.cleanLinks()) {
            return text;
        }
        final SpannableStringBuilder result = new SpannableStringBuilder(text);
        return stripIn(result) ? result : text;
    }

    public static void clean(Editable text) {
        if (text != null && Extras.cleanLinks()) {
            stripIn(text);
        }
    }

    public static boolean paste(EditText field, ClipData clip) {
        try {
            if (clip == null || clip.getItemCount() != 1) {
                return false;
            }
            final CharSequence text = clip.getItemAt(0).coerceToText(field.getContext());
            final CharSequence cleaned = cleanText(text);
            if (cleaned == text) {
                return false;
            }
            final int a = Math.max(0, field.getSelectionStart()), b = Math.max(0, field.getSelectionEnd());
            field.getText().replace(Math.min(a, b), Math.max(a, b), cleaned);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static boolean stripIn(Editable text) {
        if (AndroidUtilities.WEB_URL == null) {
            return false;
        }
        final Matcher matcher = AndroidUtilities.WEB_URL.matcher(text.toString());
        final ArrayList<int[]> places = new ArrayList<>();
        final ArrayList<String> links = new ArrayList<>();
        while (matcher.find()) {
            final String link = matcher.group(), cleaned = strip(link);
            final char next = matcher.end() < text.length() ? text.charAt(matcher.end()) : ' ';
            final boolean whole = Character.isWhitespace(next) || ".,;:!?)]>\"'»”…".indexOf(next) >= 0;
            if (whole && !cleaned.equals(link)) {
                places.add(new int[]{matcher.start(), matcher.end()});
                links.add(cleaned);
            }
        }
        for (int i = places.size() - 1; i >= 0; i--) {
            text.replace(places.get(i)[0], places.get(i)[1], links.get(i));
        }
        return !places.isEmpty();
    }

    static String strip(String link) {
        final String lower = link.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return link;
        }
        final int hash = link.indexOf('#'), end = hash < 0 ? link.length() : hash;
        final int question = link.indexOf('?');
        if (question < 0 || question > end) {
            return link;
        }
        final String host = host(lower.substring(lower.indexOf("//") + 2, question));
        if (isOn(host, TELEGRAM)) {
            return link;
        }
        final StringBuilder kept = new StringBuilder();
        boolean found = false;
        for (String part : link.substring(question + 1, end).split("&", -1)) {
            final int equals = part.indexOf('=');
            if (isMark(host, equals < 0 ? part : part.substring(0, equals))) {
                found = true;
            } else {
                kept.append(kept.length() == 0 ? "" : "&").append(part);
            }
        }
        return !found ? link : link.substring(0, question) + (kept.length() == 0 ? "" : "?" + kept) + link.substring(end);
    }

    private static String host(String address) {
        int end = 0;
        while (end < address.length() && "/\\?#".indexOf(address.charAt(end)) < 0) {
            end++;
        }
        final String host = address.substring(address.lastIndexOf('@', end) + 1, end);
        final int port = host.indexOf(':');
        return port < 0 ? host : host.substring(0, port);
    }

    private static boolean isOn(String host, String[] sites) {
        for (String site : sites) {
            if (host.equals(site) || host.endsWith("." + site)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMark(String host, String name) {
        if (matches(EVERYWHERE, 0, name)) {
            return true;
        }
        for (String[] site : SITES) {
            if (isOn(host, site[0].split(" "))) {
                return matches(site, 1, name);
            }
        }
        return false;
    }

    private static boolean matches(String[] names, int from, String name) {
        for (int i = from; i < names.length; i++) {
            if (name.equals(names[i]) || names[i].endsWith("_") && name.startsWith(names[i])) {
                return true;
            }
        }
        return false;
    }
}
