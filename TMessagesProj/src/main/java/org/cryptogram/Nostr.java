package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.util.Base64;

import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.math.ec.ECAlgorithms;
import org.bouncycastle.math.ec.ECPoint;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;

final class Nostr {

    static String[] relays = {"relay.ditto.pub", "relay.primal.net"};
    static int port = 443;
    private static final String PAGE = "https://njump.me/";
    private static final int POST = 1, ARTICLE = 30023, PROFILE = 0;
    private static final int TIMEOUT = 10_000, AHEAD = 24 * 60 * 60;
    private static final int MAX_POSTS = 200, MAX_MESSAGE = 256 * 1024, MAX_TOTAL = 16 * 1024 * 1024, MAX_TEXT = 8000, MAX_NAME = 60;
    private static final int AT_ONCE = 10;

    private Nostr() {}

    private static final String BECH32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
    private static final Pattern PROFILE_PAGE = Pattern.compile("(?i)(?:https?://)?njump\\.me/(npub1[^/?#]*?)(?:\\.rss)?/?");

    static boolean hasSecret(String typed) {
        final String text = typed.toLowerCase(Locale.US);
        return text.contains("nsec1") || text.contains("ncryptsec1");
    }

    static boolean isNpub(String typed) {
        return typed.trim().matches("(?i)(nostr:)?npub1\\S*") || PROFILE_PAGE.matcher(typed.trim()).matches();
    }

    static String address(String typed) {
        final Matcher page = PROFILE_PAGE.matcher(typed.trim());
        final String key = (page.matches() ? page.group(1) : typed.trim()).toLowerCase(Locale.US).replaceFirst("^nostr:", "");
        return hex(key) == null ? null : PAGE + key + ".rss";
    }

    static String keyOf(String address) {
        return address.startsWith(PAGE + "npub1") && address.endsWith(".rss") ? hex(address.substring(PAGE.length(), address.length() - 4)) : null;
    }

    private static int step(int sum, int value) {
        final int top = sum >>> 25;
        sum = (sum & 0x1ffffff) << 5 ^ value;
        final int[] add = {0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3};
        for (int bit = 0; bit < 5; bit++) {
            sum ^= (top >>> bit & 1) == 0 ? 0 : add[bit];
        }
        return sum;
    }

    private static int start(String prefix) {
        int sum = 1;
        for (int i = 0; i < prefix.length(); i++) {
            sum = step(sum, prefix.charAt(i) >> 5);
        }
        sum = step(sum, 0);
        for (int i = 0; i < prefix.length(); i++) {
            sum = step(sum, prefix.charAt(i) & 31);
        }
        return sum;
    }

    static String hex(String npub) {
        if (npub.length() != 63 || !npub.startsWith("npub1")) {
            return null;
        }
        final byte[] key = new byte[32];
        int sum = start("npub"), bits = 0, count = 0, at = 0;
        for (int i = 5; i < 63; i++) {
            final int value = BECH32.indexOf(npub.charAt(i));
            if (value < 0) {
                return null;
            }
            sum = step(sum, value);
            if (i < 57) {
                bits = (bits << 5 | value) & 0xfff;
                count += 5;
                if (count >= 8) {
                    count -= 8;
                    key[at++] = (byte) (bits >> count);
                }
            }
        }
        return sum == 1 ? hex(key) : null;
    }

    static String page(String id, String author, String relay) {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        final byte[] server = ("wss://" + relay).getBytes(StandardCharsets.UTF_8);
        data.write(0);
        data.write(32);
        data.write(bytes(id), 0, 32);
        data.write(1);
        data.write(server.length);
        data.write(server, 0, server.length);
        data.write(2);
        data.write(32);
        data.write(bytes(author), 0, 32);
        final StringBuilder text = new StringBuilder(PAGE).append("nevent1");
        int sum = start("nevent"), bits = 0, count = 0;
        for (byte b : data.toByteArray()) {
            bits = (bits << 8 | b & 255) & 0xffff;
            for (count += 8; count >= 5; ) {
                count -= 5;
                sum = add(text, sum, bits >> count & 31);
            }
        }
        if (count > 0) {
            sum = add(text, sum, bits << 5 - count & 31);
        }
        for (int i = 0; i < 6; i++) {
            sum = step(sum, 0);
        }
        sum ^= 1;
        for (int i = 5; i >= 0; i--) {
            text.append(BECH32.charAt(sum >>> 5 * i & 31));
        }
        return text.toString();
    }

    private static int add(StringBuilder text, int sum, int value) {
        text.append(BECH32.charAt(value));
        return step(sum, value);
    }

    static String hex(byte[] data) {
        final StringBuilder text = new StringBuilder();
        for (byte b : data) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    private static byte[] bytes(String hex) {
        final byte[] data = new byte[hex.length() / 2];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (Character.digit(hex.charAt(2 * i), 16) << 4 | Character.digit(hex.charAt(2 * i + 1), 16));
        }
        return data;
    }

    private static final Set<String> checked = ConcurrentHashMap.newKeySet();
    private static final Pattern KEY = Pattern.compile("[0-9a-f]{64}"), SIGNATURE = Pattern.compile("[0-9a-f]{128}");

    static boolean isGenuine(JSONObject event) throws Exception {
        final Object id = event.opt("id"), author = event.opt("pubkey"), signature = event.opt("sig"), date = event.opt("created_at"),
                kind = event.opt("kind"), tags = event.opt("tags"), content = event.opt("content");
        if (!(id instanceof String && author instanceof String && signature instanceof String && content instanceof String && tags instanceof JSONArray
                && kind instanceof Integer && (date instanceof Integer || date instanceof Long))
                || !KEY.matcher((String) id).matches() || !KEY.matcher((String) author).matches() || !SIGNATURE.matcher((String) signature).matches()) {
            return false;
        }
        final StringBuilder text = new StringBuilder("[0,\"").append(author).append("\",").append(date).append(',').append(kind).append(",[");
        for (int i = 0; i < ((JSONArray) tags).length(); i++) {
            final Object tag = ((JSONArray) tags).opt(i);
            if (!(tag instanceof JSONArray)) {
                return false;
            }
            text.append(i == 0 ? "[" : ",[");
            for (int k = 0; k < ((JSONArray) tag).length(); k++) {
                final Object part = ((JSONArray) tag).opt(k);
                if (!(part instanceof String)) {
                    return false;
                }
                quote(k == 0 ? text : text.append(','), (String) part);
            }
            text.append(']');
        }
        quote(text.append("],"), (String) content);
        final byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.append(']').toString().getBytes(StandardCharsets.UTF_8));
        if (!hex(hash).equals(id)) {
            return false;
        }
        if (!checked.contains(id)) {
            if (!verify(bytes((String) author), hash, bytes((String) signature))) {
                return false;
            }
            if (checked.size() > 20_000) {
                checked.clear();
            }
            checked.add((String) id);
        }
        return true;
    }

    private static void quote(StringBuilder text, String part) {
        text.append('"');
        for (int i = 0; i < part.length(); i++) {
            final char c = part.charAt(i);
            final int special = "\"\\\n\r\t\b\f".indexOf(c);
            if (special >= 0) {
                text.append('\\').append("\"\\nrtbf".charAt(special));
            } else {
                text.append(c);
            }
        }
        text.append('"');
    }

    private static final class Curve {
        static final X9ECParameters K = CustomNamedCurves.getByName("secp256k1");
        static final BigInteger P = K.getCurve().getField().getCharacteristic(), N = K.getN();
    }

    static boolean verify(byte[] author, byte[] message, byte[] signature) throws Exception {
        if (author.length != 32 || signature.length != 64) {
            return false;
        }
        final byte[] first = java.util.Arrays.copyOf(signature, 32), point = new byte[33];
        final BigInteger r = new BigInteger(1, first), s = new BigInteger(1, java.util.Arrays.copyOfRange(signature, 32, 64));
        if (r.compareTo(Curve.P) >= 0 || s.compareTo(Curve.N) >= 0) {
            return false;
        }
        point[0] = 2;
        System.arraycopy(author, 0, point, 1, 32);
        final ECPoint key;
        try {
            key = Curve.K.getCurve().decodePoint(point);
        } catch (IllegalArgumentException e) {
            return false;
        }
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final byte[] tag = digest.digest("BIP0340/challenge".getBytes(StandardCharsets.UTF_8));
        digest.update(tag);
        digest.update(tag);
        digest.update(first);
        digest.update(author);
        final BigInteger e = new BigInteger(1, digest.digest(message)).mod(Curve.N);
        final ECPoint sum = ECAlgorithms.sumOfTwoMultiplies(Curve.K.getG(), s, key, Curve.N.subtract(e).mod(Curve.N)).normalize();
        return !sum.isInfinity() && !sum.getAffineYCoord().testBitZero() && sum.getAffineXCoord().toBigInteger().equals(r);
    }

    private static final class Question {
        final String author, filter;
        final HashMap<String, JSONObject> events = new HashMap<>();
        boolean answered;
        boolean whole;

        Question(String author, String filter) {
            this.author = author;
            this.filter = filter;
        }
    }

    private static void ask(String host, List<Question> questions) throws Exception {
        final long end = System.nanoTime() + Rss.maxTime * 1_000_000L;
        final ArrayList<Socket> sockets = new ArrayList<>();
        final Timer timer = new Timer(true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                close(sockets);
            }
        }, Rss.maxTime);
        try {
            final Socket socket = connect(host, sockets, end);
            final Line line = new Line(socket);
            line.open(host);
            int asked = 0, open = 0;
            for (; asked < Math.min(AT_ONCE, questions.size()); asked++, open++) {
                line.ask(asked, questions.get(asked).filter);
            }
            final boolean[] over = new boolean[questions.size()];
            while (open > 0) {
                if (System.nanoTime() > end) {
                    throw new java.net.SocketTimeoutException();
                }
                final String text = line.read();
                final JSONArray message;
                try {
                    message = text == null ? new JSONArray() : new JSONArray(text);
                } catch (JSONException | StackOverflowError e) {
                    continue;
                }
                final String what = message.optString(0), name = message.optString(1);
                final int number = name.matches("\\d{1,4}") ? Integer.parseInt(name) : -1;
                if (number < 0 || number >= asked || over[number]) {
                    continue;
                }
                final Question question = questions.get(number);
                if (what.equals("EVENT")) {
                    final JSONObject event = message.optJSONObject(2);
                    if (event != null && question.events.size() < MAX_POSTS && question.author.equals(event.opt("pubkey")) && isGenuine(event)) {
                        question.events.put(event.getString("id"), event.put("relay", host));
                    }
                } else if (what.equals("EOSE") || what.equals("CLOSED")) {
                    question.answered = what.equals("EOSE");
                    over[number] = true;
                    open--;
                    if (question.answered) {
                        line.send("[\"CLOSE\",\"" + number + "\"]");
                    }
                    if (asked < questions.size()) {
                        line.ask(asked, questions.get(asked).filter);
                        asked++;
                        open++;
                    }
                }
            }
        } finally {
            timer.cancel();
            close(sockets);
        }
    }

    private static void close(ArrayList<Socket> sockets) {
        synchronized (sockets) {
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (Exception e) {
                }
            }
        }
    }

    private static Socket connect(String host, ArrayList<Socket> sockets, long end) throws IOException {
        IOException problem = null;
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (System.nanoTime() > end) {
                break;
            }
            final Socket plain = new Socket();
            try {
                synchronized (sockets) {
                    sockets.add(plain);
                }
                plain.setSoTimeout(TIMEOUT);
                plain.connect(new InetSocketAddress(address, port), TIMEOUT / 2);
                final SSLSocket socket = (SSLSocket) HttpsURLConnection.getDefaultSSLSocketFactory().createSocket(plain, host, port, true);
                synchronized (sockets) {
                    sockets.add(socket);
                }
                socket.setSoTimeout(TIMEOUT);
                socket.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.getSession())) {
                    throw new javax.net.ssl.SSLPeerUnverifiedException(host);
                }
                return socket;
            } catch (IOException e) {
                problem = e;
                plain.close();
            }
        }
        throw problem != null ? problem : new java.net.SocketTimeoutException();
    }

    static final class Line {
        private final DataInputStream in;
        private final OutputStream out;
        private final SecureRandom random = new SecureRandom();
        private int total, signals;

        Line(Socket socket) throws IOException {
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16 * 1024));
            out = socket.getOutputStream();
        }

        void open(String host) throws Exception {
            final byte[] nonce = new byte[16];
            random.nextBytes(nonce);
            final String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
            out.write(("GET / HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                    + "\r\nSec-WebSocket-Version: 13\r\nUser-Agent: Mozilla/5.0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final StringBuilder head = new StringBuilder();
            while (head.length() < 4 || !head.substring(head.length() - 4).equals("\r\n\r\n")) {
                if (head.length() > 16 * 1024) {
                    throw new IOException("head");
                }
                head.append((char) in.readUnsignedByte());
            }
            final String[] first = head.substring(0, head.indexOf("\r\n")).split(" ");
            if (first.length < 2 || !first[1].equals("101")) {
                throw new IOException("HTTP " + (first.length > 1 && first[1].matches("\\d{3}") ? first[1] : "?"));
            }
            final String accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)), Base64.NO_WRAP);
            if (!Pattern.compile("(?im)^Sec-WebSocket-Accept: *" + Pattern.quote(accept) + " *\\r?$").matcher(head).find()) {
                throw new IOException("accept");
            }
        }

        void ask(int number, String filter) throws IOException {
            send("[\"REQ\",\"" + number + "\"," + filter + "]");
        }

        void send(String text) throws IOException {
            send(1, text.getBytes(StandardCharsets.UTF_8));
        }

        private void send(int kind, byte[] data) throws IOException {
            final ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x80 | kind);
            if (data.length < 126) {
                frame.write(0x80 | data.length);
            } else {
                frame.write(0x80 | 126);
                frame.write(data.length >> 8);
                frame.write(data.length);
            }
            final byte[] mask = new byte[4];
            random.nextBytes(mask);
            frame.write(mask, 0, 4);
            for (int i = 0; i < data.length; i++) {
                frame.write(data[i] ^ mask[i & 3]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        String read() throws IOException {
            final ByteArrayOutputStream message = new ByteArrayOutputStream();
            boolean started = false, tooLong = false;
            while (true) {
                final int first = in.readUnsignedByte(), second = in.readUnsignedByte(), kind = first & 15;
                final boolean last = (first & 0x80) != 0;
                long length = second & 127;
                if ((first & 0x70) != 0 || (second & 0x80) != 0 || kind >= 8 && (!last || length > 125) || kind == 8) {
                    throw new IOException("frame");
                }
                length = length == 126 ? in.readUnsignedShort() : length == 127 ? in.readLong() : length;
                if (length < 0 || length + 16 > MAX_TOTAL - total) {
                    throw new IOException("too much");
                }
                total += (int) length + 16;
                if (kind >= 8) {
                    if (++signals > 100) {
                        throw new IOException("signals");
                    }
                    final byte[] data = new byte[(int) length];
                    in.readFully(data);
                    if (kind == 9) {
                        send(10, data);
                    }
                    continue;
                }
                if (kind > 2 || started == (kind != 0)) {
                    throw new IOException("frame");
                }
                started = true;
                tooLong |= message.size() + length > MAX_MESSAGE;
                final byte[] buffer = new byte[(int) Math.min(length, 16 * 1024)];
                for (long left = length; left > 0; ) {
                    final int n = (int) Math.min(left, buffer.length);
                    in.readFully(buffer, 0, n);
                    if (!tooLong) {
                        message.write(buffer, 0, n);
                    }
                    left -= n;
                }
                if (last) {
                    return tooLong ? null : message.toString("UTF-8");
                }
            }
        }
    }

    private static void ask(List<Question> questions, String[] problem) throws InterruptedException {
        final ArrayList<List<Question>> copies = new ArrayList<>();
        final CountDownLatch latch = new CountDownLatch(relays.length);
        for (String relay : relays) {
            final ArrayList<Question> own = new ArrayList<>();
            for (Question question : questions) {
                own.add(new Question(question.author, question.filter));
            }
            copies.add(own);
            final Thread thread = new Thread(() -> {
                try {
                    ask(relay, own);
                } catch (Throwable e) {
                    synchronized (problem) {
                        problem[0] = Rss.reason(e);
                    }
                } finally {
                    latch.countDown();
                }
            });
            thread.start();
        }
        latch.await();
        for (int i = 0; i < questions.size(); i++) {
            int answers = 0;
            for (List<Question> own : copies) {
                answers += own.get(i).answered ? 1 : 0;
                questions.get(i).events.putAll(own.get(i).events);
            }
            questions.get(i).answered = answers > 0;
            questions.get(i).whole = answers == relays.length;
        }
    }

    private static String filter(String key, String rest) {
        return "{\"authors\":[\"" + key + "\"]," + rest + "}";
    }

    static void loadAll(List<Rss.Site> sites, int since, Rss.Answer answer) {
        if (sites.isEmpty()) {
            return;
        }
        new Thread(() -> {
            final ArrayList<Question> questions = new ArrayList<>();
            final Rss.Channel[] channels = new Rss.Channel[sites.size()];
            final String[] problem = {t("feed.badAnswer")};
            try {
                for (Rss.Site site : sites) {
                    questions.add(new Question(keyOf(site.url), filter(keyOf(site.url),
                            "\"kinds\":[" + POST + "," + ARTICLE + "],\"since\":" + since + ",\"limit\":" + MAX_POSTS)));
                }
                ask(questions, problem);
                for (int i = 0; i < channels.length; i++) {
                    channels[i] = questions.get(i).answered || !questions.get(i).events.isEmpty() ? channel(questions.get(i)) : null;
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                for (int i = 0; i < channels.length; i++) {
                    answer.run(sites.get(i), channels[i], channels[i] == null ? problem[0] : null);
                }
            });
        }).start();
    }

    static Rss.Site find(String address) throws Exception {
        final String key = keyOf(address);
        final ArrayList<Question> questions = new ArrayList<>();
        questions.add(new Question(key, filter(key, "\"kinds\":[" + PROFILE + "],\"limit\":1")));
        questions.add(new Question(key, filter(key, "\"kinds\":[" + POST + "," + ARTICLE + "],\"limit\":1")));
        final String[] problem = {null};
        ask(questions, problem);
        JSONObject profile = null;
        for (JSONObject event : questions.get(0).events.values()) {
            if (event.getInt("kind") == PROFILE && (profile == null || event.getLong("created_at") > profile.getLong("created_at"))) {
                profile = event;
            }
        }
        if (profile == null && questions.get(1).events.isEmpty()) {
            throw new Unknown(questions.get(0).answered || questions.get(1).answered || problem[0] == null ? t("rss.noNostr") : problem[0]);
        }
        String name = "";
        try {
            final JSONObject about = new JSONObject(profile == null ? "{}" : profile.getString("content"));
            name = Rss.clean(about.optString("display_name"), MAX_NAME).replaceAll("\\s+", " ");
            name = name.isEmpty() ? Rss.clean(about.optString("name"), MAX_NAME).replaceAll("\\s+", " ") : name;
        } catch (JSONException | StackOverflowError e) {
            FileLog.e(e.toString());
        }
        name = name.isEmpty() ? address.substring(PAGE.length(), PAGE.length() + 12) + "…" : name;
        return new Rss.Site(address, true, name + " (Nostr)");
    }

    static final class Unknown extends IOException {
        Unknown(String text) {
            super(text);
        }
    }

    private static final Pattern MEDIA = Pattern.compile("(?i)https?://[^\\s?#]{1,500}\\.(?:jpe?g|png|gif|webp|avif|heic|mp4|mov|webm|m3u8)(?:[?#]\\S*)?(?=\\s|$)");
    private static final Pattern PICTURE = Pattern.compile("(?i)[^?#]*\\.(?:jpe?g|png|gif|webp)(?:[?#].*)?");
    private static final Pattern MENTION = Pattern.compile("(?:nostr:)?((?:npub|nprofile|note|nevent|naddr)1[02-9ac-hj-np-z]{6})[02-9ac-hj-np-z]{40,}");

    private static Rss.Channel channel(Question question) throws Exception {
        final Rss.Channel channel = new Rss.Channel();
        channel.partial = !question.whole;
        final int now = (int) (System.currentTimeMillis() / 1000);
        final HashMap<String, Rss.Item> articles = new HashMap<>();
        for (JSONObject event : question.events.values()) {
            final Rss.Item item = item(event, now);
            if (item == null) {
                continue;
            }
            if (event.getInt("kind") == ARTICLE) {
                final Rss.Item other = articles.get(tag(event, "d"));
                if (other != null && other.edited >= item.edited) {
                    continue;
                }
                channel.items.remove(other);
                articles.put(tag(event, "d"), item);
            }
            channel.items.add(item);
        }
        return channel;
    }

    static Rss.Item item(JSONObject event, int now) throws JSONException {
        final int kind = event.getInt("kind");
        final long date = event.getLong("created_at");
        if (kind != POST && kind != ARTICLE || date <= 0 || date > now + AHEAD || isReply(event)) {
            return null;
        }
        final Rss.Item item = new Rss.Item();
        item.edited = date;
        item.date = (int) Math.min(date, now);
        if (kind == ARTICLE) {
            final String title = tag(event, "title"), published = tag(event, "published_at");
            item.title = title == null ? "" : Rss.clean(title, 300).replaceAll("\\s+", " ");
            if (published != null && published.matches("\\d{9,10}")) {
                item.date = (int) Math.min(item.date, Long.parseLong(published));
            }
        }
        String text = event.getString("content");
        text = text.substring(0, Math.min(text.length(), 20_000));
        final Matcher media = MEDIA.matcher(text);
        final boolean attached = media.find();
        media.reset();
        while (media.find() && item.pictures.size() < Pictures.MAX_EACH) {
            if (PICTURE.matcher(media.group()).matches()) {
                item.addPicture(media.group());
            }
        }
        item.adult = tag(event, "content-warning") != null;
        text = MENTION.matcher(attached ? media.replaceAll("") : text).replaceAll("$1…");
        item.text = Rss.clean(text, MAX_TEXT);
        if (item.all().isEmpty()) {
            if (!attached) {
                return null;
            }
            item.text = t("feed.attachment");
        }
        final String id = event.getString("id");
        item.id = id.hashCode();
        item.link = page(id, event.getString("pubkey"), event.optString("relay", relays[0]));
        return item;
    }

    static boolean isReply(JSONObject event) throws JSONException {
        final JSONArray tags = event.getJSONArray("tags");
        boolean reply = false, others = false;
        for (int i = 0; i < tags.length(); i++) {
            final JSONArray tag = tags.getJSONArray(i);
            final String name = tag.optString(0);
            reply |= name.equals("e") && !tag.optString(3).equals("mention");
            others |= name.equals("p") && !tag.optString(1).equals(event.getString("pubkey"));
        }
        return reply && others;
    }

    private static String tag(JSONObject event, String name) throws JSONException {
        final JSONArray tags = event.getJSONArray("tags");
        for (int i = 0; i < tags.length(); i++) {
            if (tags.getJSONArray(i).optString(0).equals(name)) {
                return tags.getJSONArray(i).optString(1);
            }
        }
        return null;
    }
}
