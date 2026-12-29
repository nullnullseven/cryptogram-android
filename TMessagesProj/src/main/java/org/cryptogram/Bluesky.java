package org.cryptogram;

import static org.cryptogram.Lang.t;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Bluesky {

    private static final String API = "https://public.api.bsky.app/xrpc/app.bsky.feed.getAuthorFeed?filter=posts_no_replies&limit=100&actor=";
    private static final Pattern PAGE = Pattern.compile("https://bsky\\.app/profile/([A-Za-z0-9.:_-]{1,300})/rss/?");
    private static final Pattern POST = Pattern.compile("at://(did:[a-z]{1,20}:[A-Za-z0-9.:_-]{1,300})/app\\.bsky\\.feed\\.post/([A-Za-z0-9._~-]{1,100})");
    private static final HashSet<String> ADULT = new HashSet<>(Arrays.asList("porn", "sexual", "nudity", "graphic-media", "gore", "!warn"));
    private static final int AHEAD = 24 * 60 * 60, MAX_TEXT = 8000, MAX_NAME = 60;

    private Bluesky() {}

    static String actorOf(String address) {
        final Matcher page = PAGE.matcher(address);
        return page.matches() ? page.group(1) : null;
    }

    static Rss.Channel load(String actor, int now) throws Exception {
        return parse(new JSONObject(new String(Rss.load(API + actor), StandardCharsets.UTF_8)), now);
    }

    static Rss.Channel parse(JSONObject answer, int now) throws Exception {
        final Rss.Channel channel = new Rss.Channel();
        final HashSet<Integer> ids = new HashSet<>();
        final JSONArray feed = answer.getJSONArray("feed");
        boolean closed = false;
        for (int i = 0; i < feed.length(); i++) {
            final JSONObject one = feed.optJSONObject(i), post = one == null ? null : one.optJSONObject("post");
            if (post == null) {
                continue;
            }
            final JSONObject author = post.optJSONObject("author");
            final HashSet<String> labels = labels(post);
            if (author != null) {
                labels.addAll(labels(author));
            }
            if (labels.contains("!no-unauthenticated") || labels.contains("!hide") || labels.contains("!takedown")) {
                closed |= labels.contains("!no-unauthenticated");
                continue;
            }
            final Rss.Item item = item(one, post, author, now);
            if (item != null && ids.add(item.id)) {
                item.adult = !java.util.Collections.disjoint(labels, ADULT);
                channel.items.add(item);
            }
        }
        if (closed && channel.items.isEmpty()) {
            throw new Nostr.Unknown(t("rss.closed"));
        }
        return channel;
    }

    private static HashSet<String> labels(JSONObject of) {
        final HashSet<String> labels = new HashSet<>();
        final JSONArray list = of.optJSONArray("labels");
        for (int i = 0; list != null && i < list.length(); i++) {
            final JSONObject label = list.optJSONObject(i);
            if (label != null && !label.optBoolean("neg")) {
                labels.add(label.optString("val"));
            }
        }
        return labels;
    }

    private static Rss.Item item(JSONObject one, JSONObject post, JSONObject author, int now) {
        final Matcher uri = POST.matcher(post.optString("uri"));
        final JSONObject record = post.optJSONObject("record"), reason = one.optJSONObject("reason");
        if (!uri.matches() || record == null) {
            return null;
        }
        final boolean repost = reason != null && reason.optString("$type").endsWith("#reasonRepost");
        final Rss.Item item = new Rss.Item();
        item.date = Rss.date((repost ? reason : post).optString("indexedAt"));
        if (item.date <= 0 || item.date > now + AHEAD) {
            return null;
        }
        item.date = Math.min(item.date, now);
        item.id = ((repost ? "repost " : "") + uri.group()).hashCode();
        item.link = "https://bsky.app/profile/" + uri.group(1) + "/post/" + uri.group(2);
        pictures(post.optJSONObject("embed"), item);
        final JSONArray tags = record.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length(); i++) {
            item.addTag(tags.optString(i));
        }
        String text = Rss.clean(record.optString("text"), MAX_TEXT);
        if (text.isEmpty() && item.pictures.isEmpty()) {
            text = t("feed.attachment");
        }
        if (repost && author != null) {
            final String name = Rss.clean(author.optString("displayName"), MAX_NAME).replaceAll("\\s+", " ");
            text = Reposts.MARK + (name.isEmpty() ? Rss.clean(author.optString("handle"), MAX_NAME) : name) + "\n" + text;
        }
        item.text = text.trim();
        return item;
    }

    private static void pictures(JSONObject embed, Rss.Item item) {
        if (embed == null) {
            return;
        }
        final JSONObject media = embed.optJSONObject("media");
        if (media != null) {
            embed = media;
        }
        for (String[] list : new String[][]{{"images", "thumb"}, {"items", "thumbnail"}}) {
            final JSONArray images = embed.optJSONArray(list[0]);
            for (int i = 0; images != null && i < images.length(); i++) {
                final JSONObject image = images.optJSONObject(i);
                if (image != null) {
                    item.addPicture(image.optString(list[1]));
                }
            }
        }
        if (embed.optString("$type").startsWith("app.bsky.embed.video")) {
            item.addPicture(embed.optString("thumbnail"));
        }
    }
}
