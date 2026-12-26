package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.text.Html;
import android.text.InputType;
import android.util.Xml;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * News of web sites (RSS and Atom) for {@link FeedActivity}. The phone asks the sites itself, past Telegram and its proxy, and only while
 * the feed is open. What comes is not trusted: https only, limits on size and time, plain text, no pictures, nothing is stored.
 * Kept on the phone: the list of sites. Hidden with the spare passcode together with the feed.
 */
final class Rss {

    static final int MAX_SITES = 50;
    private static final int MAX_BYTES = 3 * 1024 * 1024, MAX_ITEMS = 200, MAX_HTML = 20_000, MAX_TEXT = 8000, MAX_TITLE = 300;
    private static final int TIMEOUT = 10_000, MAX_TIME = 18_000; // less than the patience of the feed
    static int maxTime = MAX_TIME; // for tests
    private static final int AHEAD = 24 * 60 * 60; // clocks and time zones of sites may be wrong
    private static final String AGENT = "Mozilla/5.0"; // says nothing about the phone

    private Rss() {}

    static final class Site {
        final String url, title;
        final boolean inFeed;

        Site(String url, boolean inFeed, String title) {
            this.url = url;
            this.inFeed = inFeed;
            this.title = title;
        }

        /** Stands where channels have theirs; those are below zero. */
        long id() {
            return 1L << 40 | url.hashCode() & 0xffffffffL;
        }
    }

    static final class Item {
        Site site;
        int id, date;
        String title = "", text = "", link;

        String all() {
            return title.isEmpty() || text.startsWith(title) ? text : text.isEmpty() ? title : title + "\n\n" + text;
        }
    }

    static final class Channel {
        String title = "";
        final ArrayList<Item> items = new ArrayList<>();
        int undated;
    }

    // ---- the list of sites ----

    static ArrayList<Site> parseSites(String text) {
        final ArrayList<Site> sites = new ArrayList<>();
        for (String line : text.split("\n")) {
            final String[] parts = line.split("\t", 3);
            if (parts.length == 3 && parts[1].startsWith("https://")) {
                sites.add(new Site(parts[1], parts[0].equals("1"), parts[2]));
            }
        }
        return sites;
    }

    static String writeSites(List<Site> sites) {
        final StringBuilder text = new StringBuilder();
        for (Site site : sites) {
            text.append(site.inFeed ? 1 : 0).append('\t').append(site.url).append('\t').append(site.title.replaceAll("\\s+", " ")).append('\n');
        }
        return text.toString();
    }

    static ArrayList<Site> sites(int account) {
        return parseSites(Extras.sites(account));
    }

    static ArrayList<Site> inFeed(int account) {
        final ArrayList<Site> sites = sites(account);
        sites.removeIf(site -> !site.inFeed);
        return sites;
    }

    /** Replaces the site, or adds it if it is new; null instead of the new one deletes it. */
    static void put(int account, String url, Site now) {
        final ArrayList<Site> sites = sites(account);
        int at = 0;
        while (at < sites.size() && !sites.get(at).url.equals(url)) {
            at++;
        }
        if (at < sites.size()) {
            sites.remove(at);
        }
        if (now != null) {
            sites.add(at, now);
        }
        Extras.setSites(account, writeSites(sites));
    }

    static void setInFeed(int account, long id, boolean value) {
        for (Site site : sites(account)) {
            if (site.id() == id) {
                put(account, site.url, new Site(site.url, value, site.title));
            }
        }
    }

    // Nostr: posts of an account come through a site that makes RSS of them. It sees who is read, and signatures are not checked.
    private static final String NOSTR = "https://njump.me/";
    private static final String BECH32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";

    /** A secret key of Nostr, typed by mistake instead of the public one: it must not leave the phone. */
    static boolean hasSecret(String typed) {
        final String text = typed.toLowerCase(Locale.US);
        return text.contains("nsec1") || text.contains("ncryptsec1");
    }

    static boolean isNpub(String typed) {
        return typed.trim().matches("(?i)(nostr:)?npub1\\S*");
    }

    /** With its check sum, so that a mistyped key is noticed on the phone; null if it is wrong. */
    private static String npub(String typed) {
        final String key = typed.trim().toLowerCase(Locale.US).replaceFirst("^nostr:", "");
        if (key.length() != 63) {
            return null;
        }
        int sum = 1;
        final int[] head = {3, 3, 3, 3, 0, 'n' & 31, 'p' & 31, 'u' & 31, 'b' & 31};
        for (int i = 0; i < head.length + 58; i++) {
            final int value = i < head.length ? head[i] : BECH32.indexOf(key.charAt(i - head.length + 5));
            if (value < 0) {
                return null;
            }
            final int top = sum >>> 25;
            sum = (sum & 0x1ffffff) << 5 ^ value;
            final int[] add = {0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3};
            for (int bit = 0; bit < 5; bit++) {
                sum ^= (top >>> bit & 1) == 0 ? 0 : add[bit];
            }
        }
        return sum == 1 ? key : null;
    }

    /** The site puts service lines around a post. */
    private static void tidyNostr(Item item, boolean media) {
        if (item.link == null || !item.link.startsWith(NOSTR)) {
            return;
        }
        item.text = item.text.replaceFirst("^In reply to \\S+\\s+_{5,}\\s*", "↩ ").trim();
        final String title = item.title, text = item.text.replaceFirst("^↩ ?", "").replaceAll("\\s+", " ");
        if (title.startsWith("Nostr event ") || !text.isEmpty() && text.startsWith(title.substring(0, Math.min(10, title.length())))) {
            item.title = ""; // the beginning of the text once more
        }
        if (item.title.isEmpty() && text.isEmpty()) {
            item.text = media ? (item.text + " " + t("feed.attachment")).trim() : "";
        }
    }

    /** What the user has typed as an https address; null if it cannot be one. */
    static String address(String typed) {
        if (hasSecret(typed)) {
            return null;
        }
        if (isNpub(typed)) {
            final String key = npub(typed);
            return key == null ? null : NOSTR + key + ".rss";
        }
        String text = typed.trim();
        final String lower = text.toLowerCase(Locale.US);
        for (String scheme : new String[]{"https://", "http://", "feed://", "feed:https://", "feed:http://"}) {
            if (lower.startsWith(scheme)) {
                text = text.substring(scheme.length());
                break;
            }
        }
        try {
            final URL url = new URL("https://" + text);
            final boolean good = !text.contains("://") || text.indexOf("://") > text.indexOf('/');
            if (!good || url.getHost().indexOf('.') <= 0 || url.getUserInfo() != null || text.matches("(?s).*[\\s\\p{Cntrl}].*")) {
                return null;
            }
            return new URL("https", java.net.IDN.toASCII(url.getHost()), url.getPort(), url.getFile()).toString(); // names like пример.рф
        } catch (Exception e) {
            return null;
        }
    }

    // ---- the network; never on the main thread ----

    static byte[] load(String address) throws IOException {
        final URL url = new URL(address);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("https?");
        }
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection(); // follows redirects, but never from https to http
        final Timer timer = new Timer(true); // a site may answer by one byte: no timeout of a single read would end that
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                connection.disconnect();
            }
        }, maxTime);
        try {
            connection.setConnectTimeout(TIMEOUT);
            connection.setReadTimeout(TIMEOUT);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", AGENT);
            connection.setRequestProperty("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, */*;q=0.5");
            final long start = System.nanoTime();
            final int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = connection.getInputStream()) {
                return read(in, start);
            }
        } finally {
            timer.cancel();
            connection.disconnect();
        }
    }

    static byte[] read(InputStream in, long start) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buffer = new byte[16 * 1024];
        for (int n; (n = in.read(buffer)) >= 0; ) {
            out.write(buffer, 0, n);
            if (out.size() > MAX_BYTES || (System.nanoTime() - start) / 1_000_000 > maxTime) {
                throw new IOException(t("feed.badAnswer"));
            }
        }
        return out.toByteArray();
    }

    interface Answer {
        /** On the main thread; the error is null if all is well. */
        void run(Site site, Channel channel, String error);
    }

    static void loadAll(List<Site> sites, Answer answer) {
        if (sites.isEmpty()) {
            return;
        }
        final ExecutorService threads = Executors.newFixedThreadPool(Math.min(3, sites.size()));
        for (Site site : sites) {
            threads.execute(() -> {
                Channel channel = null;
                String error = null;
                try {
                    channel = parse(load(site.url), (int) (System.currentTimeMillis() / 1000));
                } catch (Throwable e) { // also out of memory: one mad site must not take the app away
                    error = reason(e);
                }
                final Channel result = channel;
                final String why = error;
                AndroidUtilities.runOnUIThread(() -> answer.run(site, result, why));
            });
        }
        threads.shutdown(); // after what has been given to it
    }

    private static String reason(Throwable e) {
        final String text = e.getMessage();
        return e instanceof java.net.SocketTimeoutException ? t("feed.noAnswer")
                : text != null && text.startsWith("HTTP ") ? text
                : e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException ? t("rss.noSite")
                : t("feed.badAnswer");
    }

    /** The address may be that of the site itself: then its page tells where the news are. */
    private static void find(String address, Answer answer) {
        final Thread thread = new Thread(() -> {
            Site site = null;
            Channel channel = null;
            String error = null;
            try {
                String url = address;
                byte[] data = load(url);
                final String link = feedOf(new String(data, 0, Math.min(data.length, 300_000), StandardCharsets.UTF_8), url);
                if (link != null) {
                    data = load(url = link);
                }
                channel = parse(data, (int) (System.currentTimeMillis() / 1000));
                if (channel.items.isEmpty() && channel.undated > 0) {
                    error = t("rss.noDates");
                }
                final String title = channel.title.isEmpty() ? new URL(url).getHost() : channel.title;
                site = new Site(url, true, url.startsWith(NOSTR) ? title.replaceFirst("^Nostr notes by ", "") + " (Nostr)" : title); // names there are not unique
            } catch (Throwable e) {
                error = reason(e);
            }
            final Site found = site;
            final Channel result = channel;
            final String why = error;
            AndroidUtilities.runOnUIThread(() -> answer.run(found, result, why));
        });
        thread.start();
    }

    private static final Pattern LINK = Pattern.compile("<link\\s[^>]{1,1000}>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HREF = Pattern.compile("\\shref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);

    /** Null if this is no web page or it names no feed. */
    static String feedOf(String page, String address) {
        final String start = page.substring(0, Math.min(page.length(), 2000)).toLowerCase(Locale.US);
        if (!start.contains("<html") && !start.contains("<!doctype html")) {
            return null;
        }
        for (Matcher links = LINK.matcher(page); links.find(); ) {
            final String tag = links.group(), lower = tag.toLowerCase(Locale.US);
            final Matcher href = HREF.matcher(tag);
            if (lower.contains("alternate") && (lower.contains("application/rss+xml") || lower.contains("application/atom+xml")) && href.find()) {
                final String link = href.group(1) != null ? href.group(1) : href.group(2) != null ? href.group(2) : href.group(3);
                try {
                    return address(new URL(new URL(address), link.trim().replace("&amp;", "&")).toString());
                } catch (Exception e) {
                    // not an address: the next one
                }
            }
        }
        return null;
    }

    // ---- RSS and Atom ----

    static Channel parse(byte[] data, int now) throws Exception {
        if (new String(data, StandardCharsets.ISO_8859_1).contains("<!ENTITY")) {
            throw new IOException("entities"); // no honest feed has them, and see below
        }
        final XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); // names as they are written: content:encoded
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false); // no entities of their own: a small file could unfold into gigabytes
        try {
            xml.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true); // small mistakes are forgiven
        } catch (Exception e) {
            FileLog.e(e);
        }
        xml.setInput(new ByteArrayInputStream(data), null);
        final Channel channel = new Channel();
        final HashSet<Integer> ids = new HashSet<>();
        boolean known = false, media = false;
        Item item = null;
        String key = null, date = null;
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            final String name = xml.getName();
            if (event == XmlPullParser.END_TAG && item != null && (name.equals("item") || name.equals("entry"))) {
                tidyNostr(item, media);
                item.date = date(date);
                if (item.date == 0) {
                    channel.undated++;
                } else if (item.date <= now + AHEAD) {
                    item.date = Math.min(item.date, now);
                    item.id = (key != null ? key : item.link != null ? item.link : item.title).hashCode();
                    if (!item.all().isEmpty() && ids.add(item.id)) {
                        channel.items.add(item);
                    }
                }
                item = null;
                if (channel.items.size() >= MAX_ITEMS) {
                    break;
                }
            }
            if (event != XmlPullParser.START_TAG) {
                continue;
            }
            checkDepth(xml);
            if (!known) { // the first of all
                known = name.equals("rss") || name.equals("feed") || name.equals("rdf:RDF");
                if (!known) {
                    throw new IOException("not a feed");
                }
            } else if (name.equals("item") || name.equals("entry")) {
                item = new Item();
                key = date = null;
                media = false;
            } else if (item == null) {
                if (name.equals("title") && channel.title.isEmpty()) {
                    channel.title = plain(inside(xml), MAX_TITLE).replaceAll("\\s+", " ");
                } else if (name.equals("image") || name.equals("textInput")) {
                    inside(xml); // they have titles of their own
                }
            } else {
                switch (name) {
                    case "title":
                        item.title = plain(inside(xml), MAX_TITLE).replaceAll("\\s+", " ");
                        break;
                    case "description": case "summary": case "content": case "content:encoded":
                        final String html = inside(xml), text = plain(html, MAX_TEXT);
                        media |= html.contains("<img") || html.contains("<video");
                        if (text.length() > item.text.length()) {
                            item.text = text;
                        }
                        break;
                    case "link":
                        final String rel = xml.getAttributeValue(null, "rel"), href = xml.getAttributeValue(null, "href");
                        final String link = href != null ? href : inside(xml);
                        if (item.link == null && (rel == null || rel.equals("alternate")) && link.trim().matches("(?i)https?://\\S+")) {
                            item.link = link.trim();
                        }
                        break;
                    case "guid": case "id":
                        key = inside(xml).trim();
                        break;
                    case "pubDate": case "published": case "dc:date":
                        date = inside(xml);
                        break;
                    case "updated":
                        final String updated = inside(xml);
                        date = date == null ? updated : date;
                        break;
                    case "source":
                        inside(xml); // the feed it was taken from, with a title and dates of its own
                        break;
                }
            }
        }
        if (!known) {
            throw new IOException("empty");
        }
        return channel;
    }

    /** The parser gets slower with each tag left open: a hostile file could keep the phone busy for minutes. */
    private static void checkDepth(XmlPullParser xml) throws IOException {
        if (xml.getDepth() > 200) {
            throw new IOException("too deep");
        }
    }

    /** All the text up to the end of this tag. */
    private static String inside(XmlPullParser xml) throws Exception {
        final StringBuilder text = new StringBuilder();
        for (int depth = 1; depth > 0; ) {
            final int event = xml.next();
            if (event == XmlPullParser.END_DOCUMENT) {
                break;
            } else if (event == XmlPullParser.START_TAG) {
                checkDepth(xml);
                depth++;
            } else if (event == XmlPullParser.END_TAG) {
                depth--;
                text.append(' ');
            } else if (event == XmlPullParser.TEXT && text.length() < MAX_HTML) {
                final String part = xml.getText();
                text.append(part, 0, Math.min(part.length(), MAX_HTML - text.length()));
            }
        }
        return text.toString();
    }

    /** Nothing is loaded or run: tags are thrown away. */
    static String plain(String html, int max) {
        String text = html;
        if (text.indexOf('<') >= 0 || text.indexOf('&') >= 0) {
            text = text.replaceAll("(?is)<(script|style)\\b.*?(</\\1\\s*>|$)", " ");
            text = Html.fromHtml(text).toString();
        }
        text = text.replace("\uFFFC", "").replace('\u00A0', ' ').replaceAll("[\\p{Cntrl}&&[^\\n]]", " ").replaceAll(" {2,}", " ")
                .replaceAll("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "") // they can turn the text around
                .replaceAll(" ?\\n ?", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        if (text.length() > max) {
            text = text.substring(0, Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max) + "…";
        }
        return text;
    }

    private static final String[] DATES = {"d MMM yy HH:mm:ss Z", "d MMM yy HH:mm Z", "d MMM yy HH:mm:ss", "yy-MM-dd'T'HH:mm:ssZ", "yy-MM-dd'T'HH:mmZ",
            "yy-MM-dd'T'HH:mm:ss", "yy-MM-dd HH:mm:ss", "yy-MM-dd"};

    /** Seconds; 0 if it cannot be read. */
    static int date(String text) {
        if (text == null || text.trim().length() > 60) {
            return 0;
        }
        final String value = text.trim().replaceFirst("^\\p{L}+\\.?,?\\s+", "") // the day of the week
                .replaceFirst("(:\\d\\d)[.,]\\d+", "$1").replaceFirst("\\s*(Z|UTC?|GMT)$", text.contains("T") && text.indexOf('-') > 0 ? "+0000" : " +0000")
                .replaceFirst("([+-]\\d\\d):(\\d\\d)$", "$1$2").replaceAll("\\s+", " ");
        for (String pattern : DATES) {
            final SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            format.setLenient(false);
            try {
                final long seconds = format.parse(value).getTime() / 1000;
                return seconds > 0 && seconds < Integer.MAX_VALUE ? (int) seconds : 0;
            } catch (ParseException e) {
                // the next one
            }
        }
        return 0;
    }

    // ---- the screen ----

    public static class Screen extends UniversalFragment {

        private static final int ADD = 1, FIRST = 100;
        private ArrayList<Site> sites = new ArrayList<>();
        private boolean busy;

        @Override
        public boolean onFragmentCreate() {
            return !Duress.isActive() && super.onFragmentCreate();
        }

        @Override
        public View createView(Context context) {
            final View view = super.createView(context);
            listView.setSections();
            return view;
        }

        @Override
        protected CharSequence getTitle() {
            return t("rss.title");
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            sites = sites(currentAccount);
            items.add(UItem.asButton(ADD, R.drawable.msg_link, busy ? t("feed.loading") : t("rss.add")).accent());
            items.add(UItem.asShadow(t("rss.note") + "\n\n" + t("rss.nostr")));
            for (int i = 0; i < sites.size(); i++) {
                items.add(UItem.asCheck(FIRST + i, sites.get(i).title).setChecked(sites.get(i).inFeed));
            }
            if (!sites.isEmpty()) {
                items.add(UItem.asShadow(t("rss.use")));
            }
        }

        private void update() {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.id == ADD) {
                if (sites.size() >= MAX_SITES) {
                    error(t("rss.full", MAX_SITES));
                } else if (!busy) {
                    ask("");
                }
            } else if (item.id >= FIRST && item.id - FIRST < sites.size()) {
                setInFeed(currentAccount, sites.get(item.id - FIRST).id(), !item.checked);
                update();
            }
        }

        @Override
        protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
            if (item.id < FIRST || item.id - FIRST >= sites.size()) {
                return false;
            }
            final Site site = sites.get(item.id - FIRST);
            ItemOptions.makeOptions(this, view)
                    .add(R.drawable.msg_copy, LocaleController.getString(R.string.CopyLink), () -> AndroidUtilities.addToClipboard(site.url))
                    .add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true, () -> {
                        put(currentAccount, site.url, null);
                        update();
                    })
                    .show();
            return true;
        }

        private void error(String text) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.error, text).show();
        }

        private void ask(String typed) {
            final Context context = getParentActivity();
            if (context == null) {
                return;
            }
            final EditTextBoldCursor field = new EditTextBoldCursor(context);
            field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 17);
            field.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
            field.setHintTextColor(getThemedColor(Theme.key_dialogTextGray3));
            field.setCursorColor(getThemedColor(Theme.key_dialogTextBlack));
            field.setHint("https://");
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            field.setBackground(Theme.createEditTextDrawable(context, true));
            field.setText(typed);
            field.setSelection(field.length());
            final FrameLayout frame = new FrameLayout(context);
            frame.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, android.view.Gravity.TOP, 24, 0, 24, 0));
            showDialog(new AlertDialog.Builder(context, getResourceProvider()).setTitle(t("rss.add")).setMessage(t("rss.ask")).setView(frame)
                    .setPositiveButton(LocaleController.getString(R.string.Add), (d, w) -> {
                        AndroidUtilities.hideKeyboard(field);
                        add(field.getText().toString());
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(field)).create());
        }

        private void add(String typed) {
            final String address = address(typed);
            if (address == null) {
                error(t(hasSecret(typed) ? "rss.secret" : isNpub(typed) ? "rss.badNpub" : "rss.badAddress"));
                return;
            }
            busy = true;
            update();
            final int account = currentAccount;
            find(address, (site, channel, error) -> {
                busy = false;
                if (isFinishing() || Duress.covered()) {
                    update();
                    return;
                }
                if (error == null) {
                    put(account, site.url, site);
                }
                update();
                if (error != null) {
                    error(t("rss.failed", error));
                } else {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.done, t("rss.added", site.title)).show();
                }
            });
        }
    }
}
