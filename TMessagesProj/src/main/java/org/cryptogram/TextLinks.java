package org.cryptogram;

import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.URLSpan;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links in an encrypted text. In other messages Telegram's server marks them, here it sees only the ciphertext.
 * No names, tags or commands: a tap on them would send a word of the text to Telegram.
 */
public final class TextLinks {

    private static final int MAX = 100;
    /** Up to the first space, quote or invisible letter: a link copied together with one would lead nowhere. */
    private static final String REST = "[^\\s<>\"«»“”\\u00A0\\u200B-\\u200F\\u2028-\\u202F\\u2060-\\u2069\\uFEFF]";
    private static final Pattern LINK = Pattern.compile("(?i)(?<![\\p{L}\\p{N}@/._-])(?:(?:https?|tg|tonsite)://" + REST + "+"
            + "|(?:[a-z0-9](?:[a-z0-9-]{0,62})\\.){1,6}(?:com|org|net|info|biz|io|me|app|dev|ai|tv|cc|co|xyz|online|site|club|shop|blog|news|eu|ru|ua|by|kz|ge|am|az|uz|kg|md|lv|lt|ee"
            + "|de|at|ch|fr|be|nl|it|es|pt|pl|cz|sk|hu|ro|bg|gr|tr|il|uk|ie|se|no|fi|dk|us|ca|mx|br|ar|cn|jp|kr|in|au|nz|рф)(?![\\p{L}\\p{N}_@-])(?!\\.[\\p{L}\\p{N}])(?::[0-9]{1,5})?(?:[/?#]" + REST + "*)?)");

    private TextLinks() {}

    static final class Link {
        final int start, end;
        final String url;

        Link(int start, int end, String url) {
            this.start = start;
            this.end = end;
            this.url = url;
        }
    }

    static List<Link> find(String text) {
        final List<Link> links = new ArrayList<>();
        for (Matcher m = LINK.matcher(text); links.size() < MAX && m.find(); ) {
            final int start = m.start();
            int end = m.end();
            while (end > start && isPunctuation(text, start, end)) {
                end--;
            }
            final String link = text.substring(start, end);
            final int scheme = link.indexOf("://");
            if (scheme >= 0 && scheme + 3 >= link.length()) {
                continue; // "https://" alone
            }
            links.add(new Link(start, end, scheme > 0 && link.substring(0, scheme).matches("(?i)https?|tg|tonsite") ? link : "https://" + link));
        }
        return links;
    }

    /** Is the last letter a part of the sentence and not of the link? A hyphen and "_" belong to the link: invitations may end with them. */
    private static boolean isPunctuation(String text, int start, int end) {
        final char last = text.charAt(end - 1);
        if (".,;:!?'’*…".indexOf(last) >= 0) {
            return true;
        }
        final int pair = ")]}".indexOf(last);
        if (pair < 0) {
            return false;
        }
        int open = 0;
        for (int i = start; i < end; i++) {
            open += text.charAt(i) == "([{".charAt(pair) ? 1 : text.charAt(i) == last ? -1 : 0;
        }
        return open < 0;
    }

    public static CharSequence mark(CharSequence text) {
        if (text == null || text.length() == 0) {
            return text;
        }
        final Spannable result = text instanceof Spannable ? (Spannable) text : new SpannableStringBuilder(text);
        for (URLSpan old : result.getSpans(0, result.length(), URLSpan.class)) {
            result.removeSpan(old);
        }
        for (Link link : find(text.toString())) {
            result.setSpan(new URLSpan(link.url), link.start, link.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return result;
    }
}
