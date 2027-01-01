package org.cryptogram;

import org.signal.libsignal.protocol.DuplicateMessageException;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.NoSessionException;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.ecc.ECPrivateKey;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator;
import org.signal.libsignal.protocol.groups.GroupCipher;
import org.signal.libsignal.protocol.groups.GroupSessionBuilder;
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord;
import org.signal.libsignal.protocol.groups.state.SenderKeyStore;
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage;
import org.signal.libsignal.protocol.message.SenderKeyMessage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class GroupCrypto {

    public static final String PREFIX = "cgm1";
    public static final int MAX_CHARS = 4000;
    static final int MAX_TEXT_BYTES = 2800;
    static final int MAX_CAPTION = 1024;
    static final int MAX_FILE_BYTES = 621, MAX_FILE_EDIT = MAX_FILE_BYTES - 21;
    private static final byte TEXT = 1, FILE = 2, EDIT = 1;
    static final int NEW_KEY = 0;
    static final byte NEW_PHONE = 1, NEW_PERSON = 2;
    static final int MAX_BYTES = 2960;
    static final int BUNDLES_PER_DIRECTORY = 2;
    static final int SMALL = 8, PAIR_MESSAGES = 300;
    static final long ROTATE_SENDER_KEY_SEC = 7 * 86400;
    static final long ROTATE_WRAP_KEY_SEC = 30 * 86400;
    static final int ROTATE_AFTER_MESSAGES = 400;
    static final long PAIR_SEC = 15 * 86400;

    private static final int OLD_BUNDLE = 8 + 32 + 32 + 4 + 64;
    private static final int ASK = OLD_BUNDLE;
    private static final int BUNDLE = 8 + 32 + 32 + 32 + 4 + 64;
    private static final int WRAP = 32 + BUNDLE + Kem.PRIVATE;
    private static final int BOX = 81 + 16;
    private static final int THICK = 4 + Kem.SEALED + BOX, THIN = 4 + 4 + BOX;
    private static final int PAIR = 32 + 8 + 8 + 32 + 4;
    private static final int CERT = 32 + 4 + 64;
    private static final int LINKED = 8 + BUNDLE + CERT;
    private static final int DROP = 32 + 32 + 4 + 64;
    static final int MAX_LINKED = 2;
    static final long ASK_SEC = 3600;
    private static final long SETTLED_SEC = 3600;

    public interface Store {
        byte[] get(String key);
        void put(String key, byte[] value);
        void delete(String key);
        List<String> keys(String prefix);
        void transaction(Runnable action);
        default void compact() {}
    }

    public enum Kind {
        HELLO,
        HELLO_CHANGED,
        HELLO_BLOCKED,
        HELLO_LINKED,
        DROPPED,
        SERVICE,
        TEXT,
        NO_KEY,
        REJECTED
    }

    public static final class Result {
        public final Kind kind;
        public final String text;
        public final byte[] file;
        public List<Long> people = java.util.Collections.emptyList();
        boolean edited;
        Result(Kind kind, String text) { this(kind, text, null); }
        Result(Kind kind, String text, byte[] file) { this.kind = kind; this.text = text; this.file = file; }

        static Result opened(byte type, byte[] body) {
            return type == FILE ? new Result(Kind.TEXT, null, body) : new Result(Kind.TEXT, new String(body, StandardCharsets.UTF_8));
        }
    }

    public static final class Member {
        public long userId;
        public long relayedBy;
        public boolean verified;
        public boolean blocked;
        public int phones;
    }

    public static final class Outgoing {
        public final String text;
        private final List<byte[]> recipients;
        private final UUID distribution;
        private boolean peers;
        private byte[] told;
        private Map<String, byte[]> pairs = java.util.Collections.emptyMap();
        Outgoing(String text, List<byte[]> recipients, UUID distribution) {
            this.text = text; this.recipients = recipients; this.distribution = distribution;
        }
    }

    public static final class NobodyException extends Exception {}

    private final Store store;
    private final long me;
    private final IdentityKeyPair identity;
    private final SecureRandom random = new SecureRandom();
    private final SenderKeyStore senderKeys = new SenderKeyStore() {
        @Override
        public void storeSenderKey(SignalProtocolAddress sender, UUID id, SenderKeyRecord record) {
            store.put("sk/" + sender.getName() + "/" + id, record.serialize());
        }
        @Override
        public SenderKeyRecord loadSenderKey(SignalProtocolAddress sender, UUID id) {
            byte[] raw = store.get("sk/" + sender.getName() + "/" + id);
            try {
                return raw == null ? null : new SenderKeyRecord(raw);
            } catch (Exception e) {
                return null;
            }
        }
    };

    public GroupCrypto(Store store, long myUserId) {
        this.store = store;
        this.me = myUserId;
        byte[] raw = store.get("identity");
        try {
            if (raw == null) {
                raw = IdentityKeyPair.generate().serialize();
                store.put("identity", raw);
            }
            identity = new IdentityKeyPair(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        if (!flag("double")) {
            store.transaction(this::upgrade);
        }
    }

    private void upgrade() {
        boolean joined = false;
        Set<String> old = new LinkedHashSet<>();
        for (String path : store.keys("g/")) {
            String chat = path.substring(0, path.indexOf('/', 2));
            boolean wrap = path.equals(chat + "/wrap");
            if (!wrap && !path.startsWith(chat + "/dev/") && !path.startsWith(chat + "/pending/")) {
                continue;
            }
            byte[] value = store.get(path);
            if (wrap && value != null && value.length == 32 + OLD_BUNDLE) {
                store.delete(path);
                store.delete(path + "old");
                store.put(chat + "/want", new byte[]{1});
                joined = true;
                old.add(chat);
            } else if (!wrap && value != null && isOld(value)) {
                keepOld(path, value);
                old.add(chat);
            }
        }
        for (String chat : old) {
            byte[] state = store.get(chat + "/out");
            if (state != null && state.length >= 28 && early(Long.parseLong(chat.substring(2)), state) == null) {
                store.delete("sk/" + myName() + "/" + uuid(Arrays.copyOf(state, 16)));
                store.delete(chat + "/out");
            }
        }
        for (String path : store.keys("g/")) {
            byte[] from = path.endsWith("/from") ? store.get(path) : null;
            if (from != null && from.length == 8) {
                store.delete("g/" + ByteBuffer.wrap(from).getLong() + "/want");
            }
        }
        if (joined) {
            setFlag("before", true);
        }
        setFlag("double", true);
    }

    private static boolean isOld(byte[] record) {
        int linked = 8 + OLD_BUNDLE + CERT;
        return record.length >= 8 + OLD_BUNDLE && record.length <= 8 + OLD_BUNDLE + MAX_LINKED * linked && (record.length - 8 - OLD_BUNDLE) % linked == 0;
    }

    private void keepOld(String path, byte[] record) {
        long group = Long.parseLong(path.substring(2, path.indexOf('/', 2))), user = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
        boolean known = path.contains("/dev/");
        long newest = -1;
        for (int i = 0; i < record.length; i += i == 0 ? 8 + OLD_BUNDLE : 8 + OLD_BUNDLE + CERT) {
            long created = ByteBuffer.wrap(record).getInt(i + 80) & 0xffffffffL;
            if (known && created > 0) {
                store.put("g/" + group + "/known/" + user + "/" + name(Arrays.copyOfRange(record, i + 16, i + 48)), rootOf(record));
            }
            long by = ByteBuffer.wrap(record).getLong(i);
            newest = by == 0 || by == MOVED ? Math.max(newest, created) : newest;
        }
        if (known) {
            raiseFloor(group, user, newest);
        }
        store.put(path, ByteBuffer.allocate(8 + BUNDLE).putLong(0).putLong(user).put(record, 16, 32).array());
    }

    private byte[] mine(long group, String slot) {
        byte[] mine = store.get("g/" + group + slot);
        return mine == null || mine.length != WRAP ? null : mine;
    }

    private static byte[] myBundle(byte[] mine) {
        return Arrays.copyOfRange(mine, 32, 32 + BUNDLE);
    }

    private static byte[] kemHash(byte[] bundle) {
        return Arrays.copyOfRange(bundle, 72, 104);
    }

    private static String kemPath(long group, long user, byte[] bundle) {
        return "g/" + group + "/kem/" + user + "/" + hex(Arrays.copyOfRange(bundle, 72, 88));
    }

    private byte[] kem(long group, long user, byte[] bundle) {
        byte[] kem = store.get(kemPath(group, user, bundle));
        return kem == null || !fits(bundle, kem) ? null : kem;
    }

    private static boolean fits(byte[] bundle, byte[] kem) {
        return kem.length == Kem.PUBLIC && Arrays.equals(sha(kem), kemHash(bundle));
    }

    private void learn(long group, long user, byte[] bundle, byte[] kem) {
        Set<String> used = new LinkedHashSet<>();
        for (String dir : new String[]{"/dev/", "/pending/"}) {
            byte[] record = store.get("g/" + group + dir + user);
            for (byte[] entry : record == null ? new ArrayList<byte[]>() : entries(record)) {
                used.add(kemPath(group, user, entryBundle(entry)));
            }
        }
        String path = kemPath(group, user, bundle);
        if (!used.contains(path) || !fits(bundle, kem)) {
            return;
        }
        for (String old : store.keys("g/" + group + "/kem/" + user + "/")) {
            if (!used.contains(old)) {
                store.delete(old);
            }
        }
        store.put(path, kem);
    }

    public static boolean isOurs(String text) {
        if (text == null || text.length() < PREFIX.length() + 40 || !text.startsWith(PREFIX)) {
            return false;
        }
        return "HKDMSALEXP".indexOf(text.charAt(PREFIX.length())) >= 0 && text.indexOf(' ') < 0;
    }

    public static boolean isMessage(String text) {
        return isOurs(text) && (text.charAt(PREFIX.length()) == 'M' || isSafe(text));
    }

    public static boolean isSafe(String text) {
        return isOurs(text) && text.charAt(PREFIX.length()) == 'S';
    }

    public synchronized boolean flag(String name) {
        return store.get("flag/" + name) != null;
    }

    public synchronized void setFlag(String name, boolean value) {
        if (value) {
            store.put("flag/" + name, new byte[]{1});
        } else {
            store.delete("flag/" + name);
        }
    }

    public synchronized boolean isJoined(long group) {
        return store.get("g/" + group + "/wrap") != null;
    }

    private static final long MOVED = -1;

    public synchronized boolean move(long from, long to) {
        String old = "g/" + from, now = "g/" + to;
        byte[] mine = mine(from, "/wrap"), other = store.get(now + "/other");
        if (from >= 0 || to >= 0 || from == to || mine == null || isJoined(to)
                || other != null && ByteBuffer.wrap(other).getLong() > created(myBundle(mine))) {
            return false;
        }
        store.transaction(() -> {
            for (String slot : new String[]{"/wrap", "/wrapold", "/wrapkept"}) {
                byte[] wrap = mine(from, slot);
                if (wrap != null) {
                    byte[] unsigned = Arrays.copyOfRange(wrap, 32, 32 + BUNDLE - 64);
                    store.put(now + slot, concat(Arrays.copyOf(wrap, 32), unsigned, signHello(to, unsigned), Arrays.copyOfRange(wrap, 32 + BUNDLE, WRAP)));
                }
            }
            byte[] told = store.get(old + "/wraptold");
            if (told != null) {
                store.put(now + "/wraptold", told);
            }
            store.put(now + "/greet", new byte[]{1});
            store.put(now + "/from", ByteBuffer.allocate(8).putLong(from).array());
            for (String dir : new String[]{"/seen/", "/pending/", "/notice/", "/kem/", "/known/", "/left/"}) {
                for (String path : store.keys(old + dir)) {
                    String target = now + path.substring(old.length());
                    byte[] value = store.get(path);
                    if (value != null && store.get(target) == null) {
                        store.put(target, value);
                    }
                }
            }
            for (String path : store.keys(old + "/cut/")) {
                store.put(now + path.substring(old.length()), ByteBuffer.allocate(4).array());
            }
            for (String path : store.keys(old + "/floor/")) {
                raiseFloor(to, Long.parseLong(path.substring(path.lastIndexOf('/') + 1)), floor(from, path.substring(path.lastIndexOf('/') + 1)));
            }
            repeatDrops(to);
            for (String path : store.keys(old + "/dev/")) {
                moveDevice(path, now + path.substring(old.length()), to);
            }
        });
        return true;
    }

    private void moveDevice(String path, String target, long to) {
        byte[] known = store.get(path), there = store.get(target);
        if (known == null) {
            return;
        }
        long user = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
        boolean direct = newest(known) >= 0;
        List<byte[]> entries = entries(known);
        for (byte[] entry : entries) {
            if (ByteBuffer.wrap(entry).getLong() == 0) {
                ByteBuffer.wrap(entry).putLong(MOVED);
            }
        }
        known = concat(entries.toArray(new byte[0][]));
        if (there == null) {
            store.put(target, known);
            return;
        }
        byte[] notice = store.get("g/" + to + "/notice/" + user);
        if (notice != null && notice.length == 33 && notice[0] == NEW_PERSON && !exists(path.replace("/dev/", "/notice/"))) {
            store.delete("g/" + to + "/notice/" + user);
        }
        boolean thereDirect = newest(there) >= 0;
        if (Arrays.equals(rootOf(known), rootOf(there))) {
            for (byte[] entry : entries) {
                byte[] merged = merge(there, entry);
                if (merged != null) {
                    there = merged;
                } else {
                    List<byte[]> now = entries(there);
                    int at = find(now, entry);
                    if (at >= 0 && relayed(now.get(at)) && !relayed(entry)) {
                        ByteBuffer.wrap(now.get(at)).putLong(MOVED);
                        there = concat(now.toArray(new byte[0][]));
                    }
                }
            }
            store.put(target, there);
        } else if (user == me) {
            return;
        } else if (thereDirect && (!direct || newest(there) > newest(known))) {
            store.put("g/" + to + "/notice/" + user, rootOf(there));
            store.put("g/" + to + "/newcomer", new byte[]{1});
        } else {
            store.put(target, known);
            for (byte[] entry : entries(there)) {
                String seen = "/seen/" + user + "/" + name(entryKey(entry));
                if (store.get(path.substring(0, path.indexOf("/dev/")) + seen) == null) {
                    store.delete("g/" + to + seen);
                }
            }
        }
    }

    private static List<byte[]> entries(byte[] record) {
        List<byte[]> result = new ArrayList<>();
        result.add(Arrays.copyOf(record, 8 + BUNDLE));
        for (int i = 8 + BUNDLE; i + LINKED <= record.length; i += LINKED) {
            result.add(Arrays.copyOfRange(record, i, i + LINKED));
        }
        return result;
    }

    private static boolean wellFormed(byte[] record) {
        return record.length >= 8 + BUNDLE && (record.length - 8 - BUNDLE) % LINKED == 0 && record.length <= 8 + BUNDLE + MAX_LINKED * LINKED;
    }

    private static byte[] rootOf(byte[] record) {
        return Arrays.copyOfRange(record, 16, 48);
    }

    private static byte[] entryKey(byte[] entry) {
        return Arrays.copyOfRange(entry, 16, 48);
    }

    private static byte[] entryBundle(byte[] entry) {
        return Arrays.copyOfRange(entry, 8, 8 + BUNDLE);
    }

    private static boolean linked(byte[] entry) {
        return entry.length == LINKED;
    }

    private static byte[] entryCert(byte[] entry) {
        return linked(entry) ? Arrays.copyOfRange(entry, 8 + BUNDLE, LINKED) : null;
    }

    private static boolean relayed(byte[] entry) {
        long by = ByteBuffer.wrap(entry).getLong();
        return by != 0 && by != MOVED;
    }

    private static long certTime(byte[] cert) {
        return ByteBuffer.wrap(cert).getInt(32) & 0xffffffffL;
    }

    private static int find(List<byte[]> entries, byte[] entry) {
        for (int i = 0; i < entries.size(); i++) {
            if (linked(entries.get(i)) == linked(entry) && Arrays.equals(entryKey(entries.get(i)), entryKey(entry))) {
                return i;
            }
        }
        return -1;
    }

    private static long newest(byte[] record) {
        long newest = -1;
        for (byte[] entry : entries(record)) {
            long created = created(entryBundle(entry));
            if (!relayed(entry) && created > 0) {
                newest = Math.max(newest, created);
            }
        }
        return newest;
    }

    private static byte[] start(long user, byte[] entry) {
        if (!linked(entry)) {
            return entry;
        }
        byte[] root = ByteBuffer.allocate(8 + BUNDLE).put(entry, 0, 8).putLong(user).put(entryCert(entry), 0, 32).array();
        return concat(root, entry);
    }

    private static byte[] merge(byte[] record, byte[] entry) {
        List<byte[]> entries = entries(record);
        int at = find(entries, entry);
        if (at >= 0) {
            byte[] known = entries.get(at);
            long created = created(entryBundle(entry)), before = created(entryBundle(known));
            if (created <= before && !(created == before && ByteBuffer.wrap(entry).getLong() == 0 && ByteBuffer.wrap(known).getLong() != 0)) {
                return null;
            }
            if (ByteBuffer.wrap(known).getLong() == MOVED && relayed(entry)) {
                entry = entry.clone();
                ByteBuffer.wrap(entry).putLong(MOVED);
            }
            entries.set(at, entry);
        } else {
            if (entries.size() > MAX_LINKED) {
                int oldest = 1;
                for (int i = 2; i < entries.size(); i++) {
                    if (certTime(entryCert(entries.get(i))) < certTime(entryCert(entries.get(oldest)))) {
                        oldest = i;
                    }
                }
                if (certTime(entryCert(entries.get(oldest))) >= certTime(entryCert(entry))) {
                    return null;
                }
                entries.remove(oldest);
            }
            entries.add(entry);
        }
        return concat(entries.toArray(new byte[0][]));
    }

    private long floor(long group, String user) {
        byte[] floor = store.get("g/" + group + "/floor/" + user);
        return floor == null || floor.length != 8 ? -1 : ByteBuffer.wrap(floor).getLong();
    }

    private void raiseFloor(long group, long user, long created) {
        if (created > floor(group, "" + user)) {
            store.put("g/" + group + "/floor/" + user, ByteBuffer.allocate(8).putLong(created).array());
        }
    }

    private void cut(long group, long user, byte[] key, int messageId) {
        store.put("g/" + group + "/cut/" + user + "/" + name(key), ByteBuffer.allocate(4).putInt(messageId).array());
    }

    private void cutAll(long group, long user, byte[] record, int messageId) {
        for (byte[] entry : entries(record)) {
            if (created(entryBundle(entry)) > 0) {
                cut(group, user, entryKey(entry), messageId);
            }
        }
    }

    private boolean live(long group, long user, byte[] key) {
        byte[] record = store.get("g/" + group + "/dev/" + user);
        if (record != null) {
            for (byte[] entry : entries(record)) {
                if (created(entryBundle(entry)) > 0 && Arrays.equals(entryKey(entry), key) && !gone(user, key, entryCert(entry))) {
                    return true;
                }
            }
        }
        return false;
    }

    private long ended(long group, long user, byte[] key) {
        byte[] root = store.get("g/" + group + "/seen/" + user + "/" + name(key)), record = store.get("g/" + group + "/dev/" + user);
        byte[] time = root == null || root.length != 32 ? null : store.get(goneName(user, root, key));
        if (time != null) {
            return ByteBuffer.wrap(time).getInt() & 0xffffffffL;
        }
        if (record != null) {
            for (byte[] entry : entries(record)) {
                if (created(entryBundle(entry)) > 0) {
                    return created(entryBundle(entry));
                }
            }
        }
        return 0;
    }

    private Kind heard(long group, long user, byte[] key, int messageId) {
        if (live(group, user, key)) {
            return Kind.TEXT;
        }
        byte[] cut = store.get("g/" + group + "/cut/" + user + "/" + name(key));
        int last = cut == null || cut.length != 4 ? -1 : ByteBuffer.wrap(cut).getInt();
        if (last >= 0) {
            return messageId > 0 && messageId <= last ? Kind.TEXT : Kind.REJECTED;
        }
        byte[] root = store.get("g/" + group + "/seen/" + user + "/" + name(key));
        return cut != null || root != null && root.length == 32 && store.get(goneName(user, root, key)) != null ? Kind.NO_KEY : Kind.TEXT;
    }

    private void forgetHanded(long group, byte[] key) {
        byte[] state = store.get("g/" + group + "/out"), name = Arrays.copyOf(sha(key), 16);
        for (int i = 28; state != null && i < state.length; i += 16) {
            if (Arrays.equals(Arrays.copyOfRange(state, i, i + 16), name)) {
                store.put("g/" + group + "/out", concat(Arrays.copyOf(state, i), Arrays.copyOfRange(state, i + 16, state.length)));
                return;
            }
        }
    }

    private void retire(String chat, byte[] mine) {
        final byte[] told = store.get(chat + "/wraptold"), before = store.get(chat + "/wrapold");
        if (mine.length == WRAP && told != null && Arrays.equals(told, kemHash(myBundle(mine)))) {
            store.delete(chat + "/wrapkept");
        } else if (before != null && store.get(chat + "/wrapkept") == null) {
            store.put(chat + "/wrapkept", before);
        }
        store.put(chat + "/wrapold", mine);
    }

    public synchronized void announced(long group, String text) {
        if (!isOurs(text) || "HAKL".indexOf(text.charAt(PREFIX.length())) < 0) {
            return;
        }
        final byte[] data = Base62.decode(text, PREFIX.length() + 1);
        for (String slot : new String[]{"/wrap", "/wrapold"}) {
            final byte[] mine = mine(group, slot);
            if (data == null || data.length <= BUNDLE || mine == null || !Arrays.equals(Arrays.copyOf(data, BUNDLE), myBundle(mine))) {
                continue;
            }
            final byte[] hash = kemHash(myBundle(mine)), told = store.get("g/" + group + "/wraptold"), now = mine(group, "/wrap");
            if (Arrays.equals(hash, told) || now != null && told != null && Arrays.equals(told, kemHash(myBundle(now)))) {
                return;
            }
            if (slot.equals("/wrapold")) {
                store.delete("g/" + group + "/wrapkept");
            }
            store.put("g/" + group + "/wraptold", hash);
            return;
        }
    }

    public synchronized String join(long group, long now) {
        byte[][] result = new byte[1][], kemPublic = new byte[1][];
        store.transaction(() -> {
            byte[] old = store.get("g/" + group + "/wrap");
            if (old != null) {
                retire("g/" + group, old);
            }
            byte[] moved = store.get("g/" + group + "/from");
            if (moved != null) {
                boolean left = false;
                for (String slot : new String[]{"/wrap", "/wrapold", "/wrapkept", "/wraptold"}) {
                    String path = "g/" + ByteBuffer.wrap(moved).getLong() + slot;
                    byte[] there = store.get(path);
                    if (there != null && old != null && Arrays.equals(Arrays.copyOf(there, 32), Arrays.copyOf(old, 32))) {
                        left = true;
                    } else {
                        store.delete(path);
                    }
                }
                if (!left) {
                    store.delete("g/" + group + "/from");
                }
            }
            ECPrivateKey key = ECPrivateKey.generate();
            byte[] kem = Kem.generate(random);
            kemPublic[0] = Kem.publicKey(kem);
            byte[] unsigned = ByteBuffer.allocate(BUNDLE - 64).putLong(me).put(pub(identity.getPublicKey().getPublicKey()))
                    .put(pub(key.publicKey())).put(sha(kemPublic[0])).putInt((int) after(group, now)).array();
            byte[] bundle = concat(unsigned, signHello(group, unsigned));
            store.put("g/" + group + "/wrap", concat(key.serialize(), bundle, kem));
            store.delete("g/" + group + "/want");
            forgetPairs(group);
            repeatDrops(group);
            result[0] = bundle;
        });
        byte[] cert = store.get("mycert");
        return PREFIX + (cert == null ? "H" + Base62.encode(concat(result[0], kemPublic[0])) : "A" + Base62.encode(concat(result[0], cert, kemPublic[0])));
    }

    private void forgetPairs(long group) {
        for (String dir : new String[]{"/pout/", "/held/"}) {
            for (String path : store.keys("g/" + group + dir)) {
                store.delete(path);
            }
        }
        Set<String> own = new LinkedHashSet<>();
        for (String slot : new String[]{"/wrap", "/wrapold", "/wrapkept"}) {
            byte[] mine = mine(group, slot);
            if (mine != null) {
                own.add(hex(kemHash(myBundle(mine))));
            }
        }
        for (String path : store.keys("g/" + group + "/pin/")) {
            byte[] pair = store.get(path);
            if (pair == null || pair.length != 64 || !own.contains(hex(Arrays.copyOf(pair, 32)))) {
                store.delete(path);
            }
        }
    }

    private byte[] signHello(long group, byte[] unsigned) {
        byte[] cert = store.get("mycert");
        return identity.getPrivateKey().calculateSignature(cert == null ? signedPart("hello", group, unsigned) : signedPart("linked", group, concat(unsigned, Arrays.copyOf(cert, 32))));
    }

    private byte[] myKey() {
        return pub(identity.getPublicKey().getPublicKey());
    }

    private byte[] myRoot() {
        byte[] cert = store.get("mycert");
        return cert == null ? myKey() : Arrays.copyOf(cert, 32);
    }

    private long after(long group, long now) {
        long at = now;
        for (String slot : new String[]{"/wrap", "/wrapold"}) {
            byte[] mine = mine(group, slot);
            if (mine != null) {
                at = Math.max(at, created(myBundle(mine)) + 1);
            }
        }
        byte[] other = store.get("g/" + group + "/other"), own = store.get("g/" + group + "/dev/" + me);
        if (other != null) {
            at = Math.max(at, ByteBuffer.wrap(other).getLong() + 1);
        }
        if (own != null) {
            at = Math.max(at, newest(own) + 1);
        }
        return Math.min(at, now + 86400);
    }

    public synchronized boolean replaced(long group) {
        return !isJoined(group) && store.get("g/" + group + "/wrapold") != null;
    }

    public synchronized void leave(long group) {
        store.delete("g/" + group + "/wrap");
    }

    private int at;
    private List<Long> people;

    public Result receive(long group, long from, int messageId, boolean forwarded, String text, long now) {
        return receive(group, from, messageId, forwarded, text, now, 0);
    }

    public synchronized Result receive(long group, long from, int messageId, boolean forwarded, String text, long now, long editedAt) {
        at = messageId;
        people = new ArrayList<>();
        if (!isOurs(text)) {
            return new Result(Kind.REJECTED, null);
        }
        Result[] result = {new Result(Kind.REJECTED, null)};
        char type = text.charAt(PREFIX.length());
        try {
            if (type == 'S') {
                return group == me && from == me ? openSafe(text) : new Result(Kind.NO_KEY, null);
            }
            if (type == 'M') {
                return receiveText(group, from, messageId, forwarded, text, editedAt);
            }
            if (forwarded) {
                return result[0];
            }
            if (from == me && messageId > 0) {
                announced(group, text);
            }
            byte[] data = Base62.decode(text, PREFIX.length() + 1);
            if (data == null) {
                return result[0];
            }
            store.transaction(() -> {
                if (type == 'P') {
                    result[0] = new Result(Kind.SERVICE, null);
                } else if (type == 'H') {
                    result[0] = new Result(receiveHello(group, from, data, false, 0, now), null);
                } else if (type == 'A') {
                    result[0] = new Result(receiveHello(group, from, data, true, 0, now), null);
                } else if (type == 'X') {
                    result[0] = new Result(receiveDrop(group, from, data), null);
                } else if (type == 'E') {
                    receiveLinked(group, from, data, now);
                    result[0] = new Result(Kind.SERVICE, null);
                } else if (type == 'D') {
                    receiveDirectory(group, from, data, now);
                    result[0] = new Result(Kind.SERVICE, null);
                } else {
                    result[0] = new Result(receiveHandout(group, from, data, type == 'L', now), null);
                }
            });
        } catch (Exception | AssertionError e) {
            return new Result(Kind.REJECTED, null);
        }
        result[0].people = people;
        return result[0];
    }

    private Kind receiveHello(long group, long user, byte[] data, boolean linked, long relayedBy, long now) {
        int first = linked ? BUNDLE + CERT : BUNDLE;
        if (data.length != first + Kem.PUBLIC) {
            return Kind.REJECTED;
        }
        byte[] bundle = Arrays.copyOf(data, BUNDLE), kem = Arrays.copyOfRange(data, first, data.length);
        if (!fits(bundle, kem)) {
            return Kind.REJECTED;
        }
        Kind kind = accept(group, user, bundle, linked ? Arrays.copyOfRange(data, BUNDLE, first) : null, relayedBy, now);
        if (kind != Kind.REJECTED) {
            learn(group, user, bundle, kem);
        }
        return kind;
    }

    private boolean settled(long group, long now) {
        byte[] mine = mine(group, "/wrap");
        return store.get("g/" + group + "/wrapold") != null || mine != null && now - created(myBundle(mine)) > SETTLED_SEC;
    }

    private boolean genuine(long group, long user, byte[] bundle, byte[] cert) {
        byte[] key = identityOf(bundle), unsigned = Arrays.copyOf(bundle, BUNDLE - 64);
        try {
            if (cert != null) {
                byte[] root = Arrays.copyOf(cert, 32);
                if (Arrays.equals(root, key) || !publicKey(root).verifySignature(accountPart("link", user, concat(key, Arrays.copyOfRange(cert, 32, 36))), Arrays.copyOfRange(cert, 36, CERT))) {
                    return false;
                }
                unsigned = concat(unsigned, root);
            }
            return publicKey(key).verifySignature(signedPart(cert == null ? "hello" : "linked", group, unsigned), Arrays.copyOfRange(bundle, BUNDLE - 64, BUNDLE));
        } catch (Exception e) {
            return false;
        }
    }

    private static String goneName(long user, byte[] root, byte[] key) {
        return "gone/" + user + "/" + name(concat(root, key));
    }

    private boolean gone(long user, byte[] key, byte[] cert) {
        byte[] time = cert == null ? null : store.get(goneName(user, Arrays.copyOf(cert, 32), key));
        return time != null && (ByteBuffer.wrap(time).getInt() & 0xffffffffL) >= certTime(cert);
    }

    private boolean trusted(long group, long user, byte[] key) {
        byte[] verified = store.get("verified/" + user);
        return verified == null || Arrays.equals(verified, key) || Arrays.equals(verified, store.get("g/" + group + "/seen/" + user + "/" + name(key)));
    }

    private Kind accept(long group, long from, byte[] bundle, byte[] cert, long relayedBy, long now) {
        long created = created(bundle);
        if (from <= 0 || created <= 0 || ByteBuffer.wrap(bundle).getLong() != from || created > now + 86400 || !genuine(group, from, bundle, cert)) {
            return Kind.REJECTED;
        }
        byte[] key = identityOf(bundle), root = cert == null ? key : Arrays.copyOf(cert, 32);
        if (gone(from, key, cert)) {
            byte[] drop = from == me ? store.get("gonemsg/" + name(key)) : null;
            if (drop != null && drop.length == DROP && relayedBy == 0 && created > (ByteBuffer.wrap(drop).getInt(64) & 0xffffffffL)) {
                store.put("g/" + group + "/drop/" + name(key), drop);
            }
            return Kind.REJECTED;
        }
        byte[] entry = concat(ByteBuffer.allocate(8).putLong(relayedBy).array(), bundle, cert == null ? new byte[0] : cert);
        if (from == me) {
            return acceptOwn(group, key, root, entry, created);
        }
        byte[] known = store.get("g/" + group + "/dev/" + from);
        byte[] verified = store.get("verified/" + from);
        boolean blocked = verified != null && !Arrays.equals(verified, root);
        if (known == null) {
            if (blocked) {
                return relayedBy == 0 ? hold(group, from, key, root, entry) : Kind.REJECTED;
            }
            saveDevice(group, from, start(from, entry));
            if (relayedBy == 0) {
                newcomer(group);
            }
            if (group < 0) {
                store.put("g/" + group + "/notice/" + from, concat(new byte[]{NEW_PERSON}, key));
                if (settled(group, now)) {
                    people.add(from);
                }
            }
            return Kind.HELLO;
        }
        if (Arrays.equals(rootOf(known), root)) {
            return update(group, from, known, entry, created);
        }
        if (relayedBy != 0 || created <= Math.max(newest(known), floor(group, "" + from))) {
            return Kind.SERVICE;
        }
        if (blocked) {
            return hold(group, from, key, root, entry);
        }
        cutAll(group, from, known, at);
        saveDevice(group, from, start(from, entry));
        newcomer(group);
        store.put("g/" + group + "/notice/" + from, root);
        return Kind.HELLO_CHANGED;
    }

    private Kind update(long group, long user, byte[] known, byte[] entry, long created) {
        List<byte[]> entries = entries(known);
        int at = find(entries, entry);
        byte[] before = at < 0 ? null : entries.get(at), after = merge(known, entry);
        if (after == null) {
            return Kind.SERVICE;
        }
        long newest = newest(known);
        saveDevice(group, user, after);
        boolean direct = !relayed(entry);
        if (before != null && created(entryBundle(before)) > 0) {
            if (ByteBuffer.wrap(before).getLong() == MOVED && !Arrays.equals(Arrays.copyOfRange(before, 48, 80), Arrays.copyOfRange(entry, 48, 80))) {
                forgetHanded(group, entryKey(entry));
                if (direct) {
                    newcomer(group);
                }
            }
            return Kind.SERVICE;
        }
        store.put("g/" + group + "/fresh", new byte[]{1});
        String familiar = "g/" + group + "/known/" + user + "/" + name(entryKey(entry));
        boolean met = Arrays.equals(store.get(familiar), rootOf(known)) || user != me && entries.size() == 1 && !linked(entry);
        store.delete(familiar);
        if (!direct) {
            return Kind.SERVICE;
        }
        newcomer(group);
        if (met) {
            if (user == me) {
                greet(group);
            }
            return Kind.HELLO;
        }
        if (user == me) {
            greet(group);
        }
        if (user != me && created > newest && store.get("g/" + group + "/notice/" + user) == null) {
            store.put("g/" + group + "/notice/" + user, concat(new byte[]{NEW_PHONE}, entryKey(entry)));
        }
        return Kind.HELLO_LINKED;
    }

    private Kind hold(long group, long user, byte[] key, byte[] root, byte[] entry) {
        String path = "g/" + group + "/pending/" + user, seen = "g/" + group + "/seen/" + user + "/" + name(key);
        byte[] pending = store.get(path), next;
        if (pending != null && Arrays.equals(rootOf(pending), root)) {
            next = merge(pending, entry);
        } else {
            next = pending == null || newest(pending) < created(entryBundle(entry)) ? start(user, entry) : null;
        }
        if (next != null) {
            store.put(path, next);
        }
        if (store.get(seen) != null) {
            store.put(seen, new byte[]{1});
        }
        return Kind.HELLO_BLOCKED;
    }

    private Kind acceptOwn(long group, byte[] key, byte[] root, byte[] entry, long created) {
        String path = "g/" + group + "/dev/" + me;
        byte[] own = store.get(path), mine = mine(group, "/wrap");
        if (Arrays.equals(key, myKey())) {
            if (!relayed(entry) && at > 0 && mine != null && Arrays.equals(entryBundle(entry), myBundle(mine))) {
                for (String cut : store.keys("g/" + group + "/cut/" + me + "/")) {
                    byte[] last = store.get(cut);
                    if (last != null && ByteBuffer.wrap(last).getInt() < 0) {
                        store.put(cut, ByteBuffer.allocate(4).putInt(at).array());
                    }
                }
            }
            return Kind.SERVICE;
        }
        if (Arrays.equals(root, myRoot())) {
            ByteBuffer.wrap(entry).putLong(0);
            if (own != null && Arrays.equals(rootOf(own), root)) {
                return update(group, me, own, entry, created);
            }
            saveDevice(group, me, start(me, entry));
            store.put("g/" + group + "/fresh", new byte[]{1});
            newcomer(group);
            greet(group);
            return Kind.HELLO_LINKED;
        }
        if (relayed(entry)) {
            return Kind.SERVICE;
        }
        long newest = mine == null ? Long.MAX_VALUE : created(myBundle(mine));
        if (mine != null && own != null) {
            newest = Math.max(newest, newest(own));
        }
        rememberOther(group, created);
        if (created > newest) {
            retire("g/" + group, mine);
            store.delete("g/" + group + "/wrap");
            store.delete(path);
            return Kind.HELLO_CHANGED;
        }
        return Kind.SERVICE;
    }

    private void rememberOther(long group, long created) {
        byte[] other = store.get("g/" + group + "/other");
        if (other == null || created > ByteBuffer.wrap(other).getLong()) {
            store.put("g/" + group + "/other", ByteBuffer.allocate(8).putLong(created).array());
        }
    }

    public synchronized boolean otherSeen(long group) {
        return store.get("g/" + group + "/other") != null;
    }

    private void greet(long group) {
        if (isJoined(group)) {
            store.put("g/" + group + "/greet", new byte[]{1});
        }
    }

    private void newcomer(long group) {
        store.put("g/" + group + "/newcomer", new byte[]{1});
        repeatDrops(group);
    }

    private void repeatDrops(long group) {
        for (String path : store.keys("gonemsg/")) {
            byte[] drop = store.get(path);
            if (drop != null) {
                store.put("g/" + group + "/drop/" + path.substring("gonemsg/".length()), drop);
            }
        }
    }

    private void saveDevice(long group, long user, byte[] record) {
        store.put("g/" + group + "/dev/" + user, record);
        for (byte[] entry : entries(record)) {
            if (created(entryBundle(entry)) > 0) {
                store.put("g/" + group + "/seen/" + user + "/" + name(entryKey(entry)), linked(entry) ? rootOf(record) : new byte[]{1});
            }
        }
        store.delete("g/" + group + "/pending/" + user);
    }

    private static boolean dropSigned(long user, byte[] data) {
        try {
            return data.length == DROP && publicKey(Arrays.copyOf(data, 32)).verifySignature(accountPart("drop", user, Arrays.copyOf(data, DROP - 64)), Arrays.copyOfRange(data, DROP - 64, DROP));
        } catch (Exception e) {
            return false;
        }
    }

    private void saveGone(long user, byte[] data) {
        String path = goneName(user, Arrays.copyOf(data, 32), Arrays.copyOfRange(data, 32, 64));
        byte[] time = Arrays.copyOfRange(data, 64, 68), known = store.get(path);
        if (known == null || (ByteBuffer.wrap(known).getInt() & 0xffffffffL) < (ByteBuffer.wrap(time).getInt() & 0xffffffffL)) {
            store.put(path, time);
        }
    }

    private Kind receiveDrop(long group, long from, byte[] data) {
        if (from <= 0 || !dropSigned(from, data)) {
            return Kind.REJECTED;
        }
        byte[] root = Arrays.copyOf(data, 32), key = Arrays.copyOfRange(data, 32, 64);
        byte[] cert = store.get("mycert");
        saveGone(from, data);
        if (from == me && Arrays.equals(root, myRoot())) {
            if (cert != null && Arrays.equals(key, myKey())) {
                if (!gone(me, key, cert)) {
                    return Kind.SERVICE;
                }
                store.delete("mycert");
                rebase();
                return Kind.HELLO_CHANGED;
            }
            byte[] told = store.get("gonemsg/" + name(key)), phone = store.get("phones/" + name(key));
            long time = ByteBuffer.wrap(data).getInt(64) & 0xffffffffL;
            if ((told == null || told.length != DROP || (ByteBuffer.wrap(told).getInt(64) & 0xffffffffL) < time)
                    && (phone == null || (ByteBuffer.wrap(phone).getInt(32) & 0xffffffffL) <= time)) {
                store.put("gonemsg/" + name(key), data);
            }
        }
        boolean[] removed = new boolean[1];
        for (String path : store.keys("g/")) {
            if (path.endsWith("/dev/" + from) || path.endsWith("/pending/" + from)) {
                boolean now = remove(path, from), here = path.startsWith("g/" + group + "/");
                removed[0] |= now && path.startsWith("g/" + group + "/dev/");
                byte[] own = now && !here && from == me ? store.get(path) : null;
                String chat = path.substring(0, path.indexOf('/', 2));
                if (own != null && Arrays.equals(root, myRoot()) && created(entryBundle(entries(own).get(0))) == 0 && store.get(chat + "/wrap") != null) {
                    store.put(chat + "/drop/" + name(key), data);
                }
            }
        }
        byte[] cut = store.get("g/" + group + "/cut/" + from + "/" + name(key));
        if (at > 0 && (removed[0] || cut == null || ByteBuffer.wrap(cut).getInt() < 0)) {
            cut(group, from, key, at);
        }
        return removed[0] ? Kind.DROPPED : Kind.SERVICE;
    }

    private boolean remove(String path, long user) {
        byte[] record = store.get(path);
        if (record == null) {
            return false;
        }
        List<byte[]> left = new ArrayList<>(), all = entries(record);
        for (byte[] entry : all) {
            if (!gone(user, entryKey(entry), entryCert(entry))) {
                left.add(entry);
            }
        }
        if (left.size() == all.size()) {
            return false;
        }
        if (path.contains("/dev/")) {
            raiseFloor(Long.parseLong(path.substring(2, path.indexOf('/', 2))), user, newest(record));
        }
        store.put(path, concat(left.toArray(new byte[0][])));
        return true;
    }

    private void rebase() {
        for (String path : store.keys("g/")) {
            if (path.endsWith("/wrap")) {
                byte[] mine = store.get(path);
                if (mine != null) {
                    retire(path.substring(0, path.length() - "/wrap".length()), mine);
                }
                store.delete(path);
            } else if (path.endsWith("/dev/" + me)) {
                byte[] own = store.get(path);
                if (own != null) {
                    long group = Long.parseLong(path.substring(2, path.indexOf('/', 2)));
                    rememberOther(group, newest(own));
                    cutAll(group, me, own, -1);
                }
                store.delete(path);
            }
        }
    }

    public synchronized boolean isMain() {
        return store.get("mycert") == null;
    }

    public synchronized boolean joinedAnywhere() {
        if (flag("before")) {
            return true;
        }
        for (String path : store.keys("g/")) {
            if (path.endsWith("/wrap") || path.endsWith("/wrapold")) {
                return true;
            }
        }
        return false;
    }

    public synchronized Map<String, Long> linkedPhones() {
        Map<String, Long> result = new java.util.TreeMap<>();
        for (String path : store.keys("phones/")) {
            byte[] value = store.get(path);
            if (value != null) {
                result.put(path.substring("phones/".length()), ByteBuffer.wrap(value).getInt(32) & 0xffffffffL);
            }
        }
        return result;
    }

    public synchronized String askLink(long now) {
        ECPrivateKey key = ECPrivateKey.generate();
        byte[] unsigned = ByteBuffer.allocate(ASK - 64).putLong(me).put(myKey()).put(pub(key.publicKey())).putInt((int) now).array();
        store.transaction(() -> {
            store.put("pair/ask", concat(key.serialize(), unsigned));
            store.delete("pair/root");
            store.delete("pair/answer");
        });
        return PREFIX + "P" + Base62.encode(concat(new byte[]{1}, unsigned, identity.getPrivateKey().calculateSignature(accountPart("ask", me, unsigned))));
    }

    public static int linkStep(String text) {
        byte[] data = isOurs(text) && text.charAt(PREFIX.length()) == 'P' ? Base62.decode(text, PREFIX.length() + 1) : null;
        return data == null || data.length == 0 ? 0 : data[0];
    }

    private byte[] ask(String text, long now) {
        byte[] data = linkStep(text) != 1 ? null : Base62.decode(text, PREFIX.length() + 1);
        if (data == null || data.length != 1 + ASK) {
            return null;
        }
        byte[] ask = Arrays.copyOfRange(data, 1, data.length), key = identityOf(ask);
        try {
            if (ByteBuffer.wrap(ask).getLong() != me || Arrays.equals(key, myKey()) || Math.abs(now - (ByteBuffer.wrap(ask).getInt(72) & 0xffffffffL)) > ASK_SEC
                    || !publicKey(key).verifySignature(accountPart("ask", me, Arrays.copyOf(ask, ASK - 64)), Arrays.copyOfRange(ask, ASK - 64, ASK))) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        return ask;
    }

    public synchronized boolean isAsk(String text, long now) {
        return isMain() && ask(text, now) != null;
    }

    public synchronized boolean isAskForMain(String text, long now) {
        return !isMain() && ask(text, now) != null;
    }

    public synchronized boolean mustAsk(long group) {
        return isMain() && !isJoined(group) && linkedPhones().isEmpty() && store.get("g/" + group + "/want") == null
                && (replaced(group) || !flag("alone") && (otherSeen(group) || !joinedAnywhere()));
    }

    public synchronized boolean hasRoomFor(String text, long now) {
        byte[] ask = ask(text, now);
        return isMain() && ask != null && (linkedPhones().size() < MAX_LINKED || linkedPhones().containsKey(name(identityOf(ask))));
    }

    public synchronized String offer(String text, long now) {
        byte[] ask = ask(text, now);
        if (ask == null || !isMain()) {
            return null;
        }
        byte[] unsigned = concat(myKey(), Arrays.copyOfRange(ask, 8, 72));
        return PREFIX + "P" + Base62.encode(concat(new byte[]{2}, unsigned, identity.getPrivateKey().calculateSignature(accountPart("offer", me, unsigned))));
    }

    private String linkCode(byte[] root, byte[] key) {
        try {
            return new NumericFingerprintGenerator(5200).createFor(2, accountPart("main phone", me, new byte[0]), new IdentityKey(publicKey(root)),
                    accountPart("new phone", me, new byte[0]), new IdentityKey(publicKey(key))).getDisplayableFingerprint().getDisplayText();
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized String askCode(String text, long now) {
        byte[] ask = ask(text, now);
        return ask == null || !isMain() ? null : linkCode(myKey(), identityOf(ask));
    }

    private byte[] offerRoot(String text) {
        byte[] data = linkStep(text) != 2 ? null : Base62.decode(text, PREFIX.length() + 1), ask = store.get("pair/ask");
        if (data == null || data.length != 1 + 96 + 64 || ask == null || !isMain()) {
            return null;
        }
        byte[] unsigned = Arrays.copyOfRange(data, 1, 97), root = Arrays.copyOf(unsigned, 32);
        try {
            if (Arrays.equals(root, myKey()) || !Arrays.equals(Arrays.copyOfRange(unsigned, 32, 96), Arrays.copyOfRange(ask, 40, 104))
                    || !publicKey(root).verifySignature(accountPart("offer", me, unsigned), Arrays.copyOfRange(data, 97, data.length))) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        return root;
    }

    public synchronized String offerCode(String text) {
        byte[] root = offerRoot(text);
        return root == null ? null : linkCode(root, myKey());
    }

    private static byte[] offerName(String offer) {
        return sha(offer.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized String ready(String offer) {
        if (offerRoot(offer) == null) {
            return null;
        }
        byte[] name = offerName(offer);
        return PREFIX + "P" + Base62.encode(concat(new byte[]{4}, name, identity.getPrivateKey().calculateSignature(accountPart("ready", me, name))));
    }

    public synchronized boolean isReady(String text, String askText, String offer, long now) {
        byte[] data = linkStep(text) != 4 ? null : Base62.decode(text, PREFIX.length() + 1), ask = isMain() ? ask(askText, now) : null;
        if (data == null || data.length != 1 + 32 + 64 || ask == null || !Arrays.equals(Arrays.copyOfRange(data, 1, 33), offerName(offer))) {
            return false;
        }
        try {
            return publicKey(identityOf(ask)).verifySignature(accountPart("ready", me, offerName(offer)), Arrays.copyOfRange(data, 33, data.length));
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized List<Long> acceptOffer(String text) {
        byte[] root = offerRoot(text);
        if (root == null) {
            return null;
        }
        store.put("pair/root", root);
        byte[] answer = store.get("pair/answer");
        return answer == null ? null : finishLink(new String(answer, StandardCharsets.UTF_8));
    }

    public synchronized String approve(String text, Collection<Long> chats, long now) {
        byte[] ask = ask(text, now);
        if (ask == null || !hasRoomFor(text, now)) {
            return null;
        }
        byte[] key = identityOf(ask);
        byte[] gone = store.get(goneName(me, myKey(), key));
        long time = gone == null ? now : Math.max(now, (ByteBuffer.wrap(gone).getInt() & 0xffffffffL) + 1);
        byte[] when = ByteBuffer.allocate(4).putInt((int) time).array();
        byte[] cert = concat(myKey(), when, identity.getPrivateKey().calculateSignature(accountPart("link", me, concat(key, when))));
        List<byte[]> drops = new ArrayList<>();
        for (String path : store.keys("gonemsg/")) {
            byte[] drop = store.get(path);
            if (drop != null && drop.length == DROP && !Arrays.equals(Arrays.copyOfRange(drop, 32, 64), key) && Arrays.equals(Arrays.copyOf(drop, 32), myKey()) && drops.size() < 8) {
                drops.add(drop);
            }
        }
        List<Long> list = new ArrayList<>(chats);
        int count = Math.min(150, list.size());
        ByteBuffer content = ByteBuffer.allocate(1 + drops.size() * DROP + count * 8);
        content.put((byte) drops.size());
        for (byte[] drop : drops) {
            content.put(drop);
        }
        for (int i = 0; i < count; i++) {
            content.putLong(list.get(i));
        }
        try {
            byte[] sealed = publicKey(Arrays.copyOfRange(ask, 40, 72)).seal(content.array(), "Cryptogram new phone", concat(myKey(), key));
            byte[] unsigned = concat(key, cert, sealed);
            String answer = PREFIX + "P" + Base62.encode(concat(new byte[]{3}, unsigned, identity.getPrivateKey().calculateSignature(accountPart("answer", me, unsigned))));
            store.transaction(() -> {
                store.put("phones/" + name(key), concat(key, when));
                store.delete("gonemsg/" + name(key));
                for (String path : store.keys("g/")) {
                    if (path.endsWith("/drop/" + name(key))) {
                        store.delete(path);
                    }
                }
            });
            return answer;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public synchronized List<Long> finishLink(String text) {
        byte[] data = linkStep(text) != 3 ? null : Base62.decode(text, PREFIX.length() + 1), ask = store.get("pair/ask"), root = store.get("pair/root");
        if (data == null || data.length < 1 + 32 + CERT + 64 || ask == null || !isMain() || !Arrays.equals(Arrays.copyOfRange(data, 1, 33), myKey())) {
            return null;
        }
        if (root == null) {
            store.put("pair/answer", text.getBytes(StandardCharsets.UTF_8));
            return null;
        }
        byte[] unsigned = Arrays.copyOfRange(data, 1, data.length - 64), cert = Arrays.copyOfRange(unsigned, 32, 32 + CERT);
        try {
            if (!Arrays.equals(root, Arrays.copyOf(cert, 32)) || !publicKey(root).verifySignature(accountPart("answer", me, unsigned), Arrays.copyOfRange(data, data.length - 64, data.length))
                    || !publicKey(root).verifySignature(accountPart("link", me, concat(myKey(), Arrays.copyOfRange(cert, 32, 36))), Arrays.copyOfRange(cert, 36, CERT)) || gone(me, myKey(), cert)) {
                return null;
            }
            ByteBuffer content = ByteBuffer.wrap(new ECPrivateKey(Arrays.copyOf(ask, 32)).open(Arrays.copyOfRange(unsigned, 32 + CERT, unsigned.length), "Cryptogram new phone", concat(root, myKey())));
            List<byte[]> drops = new ArrayList<>();
            for (int i = content.get(); i > 0; i--) {
                byte[] drop = bytes(content, DROP);
                if (dropSigned(me, drop) && Arrays.equals(Arrays.copyOf(drop, 32), root)) {
                    drops.add(drop);
                }
            }
            List<Long> chats = new ArrayList<>();
            while (content.remaining() >= 8) {
                chats.add(content.getLong());
            }
            store.transaction(() -> {
                rebase();
                for (String prefix : new String[]{"phones/", "gonemsg/", "pair/"}) {
                    for (String path : store.keys(prefix)) {
                        store.delete(path);
                    }
                }
                store.put("mycert", cert);
                for (byte[] drop : drops) {
                    saveGone(me, drop);
                    store.put("gonemsg/" + name(Arrays.copyOfRange(drop, 32, 64)), drop);
                }
            });
            return chats;
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized void becomeMain() {
        store.transaction(() -> {
            if (store.get("mycert") != null) {
                store.delete("mycert");
                for (String path : store.keys("gonemsg/")) {
                    store.delete(path);
                }
                rebase();
            }
        });
    }

    public synchronized String drop(String phone, long now) {
        byte[] known = store.get("phones/" + phone);
        if (known == null || !isMain()) {
            return null;
        }
        byte[] key = Arrays.copyOf(known, 32);
        long time = Math.max(now, ByteBuffer.wrap(known).getInt(32) & 0xffffffffL);
        byte[] unsigned = concat(myKey(), key, ByteBuffer.allocate(4).putInt((int) time).array());
        byte[] data = concat(unsigned, identity.getPrivateKey().calculateSignature(accountPart("drop", me, unsigned)));
        store.transaction(() -> {
            saveGone(me, data);
            store.put("gonemsg/" + phone, data);
            store.delete("phones/" + phone);
            for (String path : store.keys("g/")) {
                if (path.endsWith("/wrap")) {
                    store.put(path.substring(0, path.length() - 4) + "drop/" + phone, data);
                } else if (path.endsWith("/dev/" + me)) {
                    remove(path, me);
                    store.put(path.substring(0, path.indexOf("dev/")) + "drop/" + phone, data);
                }
            }
        });
        return PREFIX + "X" + Base62.encode(data);
    }

    public synchronized List<Outgoing> drops(long group) {
        List<Outgoing> out = new ArrayList<>();
        for (String path : store.keys("g/" + group + "/drop/")) {
            byte[] drop = store.get(path);
            if (drop != null) {
                out.add(new Outgoing(PREFIX + "X" + Base62.encode(drop), null, null));
            }
        }
        return out;
    }

    private List<Long> chatsWith(String part) {
        Set<Long> result = new LinkedHashSet<>();
        for (String key : store.keys("g/")) {
            int at = key.indexOf('/', 2);
            if (at > 0 && key.startsWith(part, at)) {
                result.add(Long.parseLong(key.substring(2, at)));
            }
        }
        return new ArrayList<>(result);
    }

    public synchronized List<Long> chatsToDrop() {
        return chatsWith("/drop/");
    }

    public synchronized List<Long> chatsToJoin() {
        return chatsWith("/want");
    }

    public synchronized void want(long group, boolean value) {
        if (value && !isJoined(group)) {
            store.put("g/" + group + "/want", new byte[]{1});
        } else {
            store.delete("g/" + group + "/want");
        }
    }

    private void receiveLinked(long group, long from, byte[] data, long now) {
        int size = BUNDLE + CERT + Kem.PUBLIC;
        if (group > 0 || from <= 0 || data.length % size != 0) {
            return;
        }
        for (int i = 0; i < data.length; i += size) {
            byte[] hello = Arrays.copyOfRange(data, i, i + size);
            receiveHello(group, ByteBuffer.wrap(hello).getLong(), hello, true, from, now);
        }
    }

    private void receiveDirectory(long group, long from, byte[] data, long now) {
        int size = BUNDLE + Kem.PUBLIC;
        if (group > 0 || from <= 0 || data.length % size != 0) {
            return;
        }
        for (int i = 0; i < data.length; i += size) {
            byte[] hello = Arrays.copyOfRange(data, i, i + size);
            long user = ByteBuffer.wrap(hello).getLong();
            if (user != me) {
                receiveHello(group, user, hello, false, from, now);
            }
        }
        store.delete("g/" + group + "/newcomer");
    }

    private Kind receiveHandout(long group, long from, byte[] data, boolean linked, long now) {
        Kind[] hello = new Kind[1];
        Kind result = openHandout(group, from, data, linked, now, hello);
        return hello[0] == Kind.HELLO || hello[0] == Kind.HELLO_LINKED || hello[0] == Kind.HELLO_CHANGED ? hello[0] : result;
    }

    private Kind openHandout(long group, long from, byte[] data, boolean linked, long now, Kind[] hello) {
        int first = linked ? BUNDLE + CERT : BUNDLE;
        if (data.length < first + 1 + 16 + 12 + 2 + 1 + 64) {
            return Kind.REJECTED;
        }
        byte[] bundle = Arrays.copyOf(data, BUNDLE);
        byte[] cert = linked ? Arrays.copyOfRange(data, BUNDLE, first) : null;
        byte[] key = identityOf(bundle);
        byte[] body = Arrays.copyOf(data, data.length - 64);
        if (from == me && Arrays.equals(key, myKey())) {
            return Kind.SERVICE;
        }
        try {
            if (ByteBuffer.wrap(bundle).getLong() != from
                    || !publicKey(key).verifySignature(signedPart("handout", group, body), Arrays.copyOfRange(data, data.length - 64, data.length))) {
                return Kind.REJECTED;
            }
            Kind kind = hello[0] = accept(group, from, bundle, cert, 0, now);
            if (from == me && !Arrays.equals(myRoot(), cert == null ? key : Arrays.copyOf(cert, 32))) {
                return Kind.SERVICE;
            }
            if (store.get("g/" + group + "/seen/" + from + "/" + name(key)) == null || kind == Kind.REJECTED || kind == Kind.HELLO_BLOCKED) {
                return kind == Kind.HELLO_BLOCKED ? kind : Kind.REJECTED;
            }
            if (!trusted(group, from, key)) {
                return Kind.REJECTED;
            }
            ByteBuffer in = ByteBuffer.wrap(body);
            in.position(first);
            int extra = in.get();
            if (extra != 0 && extra != 1) {
                return Kind.REJECTED;
            }
            if (extra == 1) {
                byte[] kem = bytes(in, Kem.PUBLIC);
                if (!fits(bundle, kem)) {
                    return Kind.REJECTED;
                }
                learn(group, from, bundle, kem);
            }
            byte[] distribution = bytes(in, 16);
            byte[] nonce = bytes(in, 12);
            byte[] sealed = bytes(in, in.getShort());
            byte[] context = context(group, key, distribution);
            byte[] content = null, thick = bytes(in, (in.get() & 255) * THICK), thin = bytes(in, in.remaining());
            if (thin.length % THIN != 0) {
                return Kind.REJECTED;
            }
            String pins = "g/" + group + "/pin/" + name(key) + "/", held = "g/" + group + "/held/" + name(key) + "/";
            boolean lost = false, paired = false;
            for (String slot : new String[]{"/wrap", "/wrapold", "/wrapkept"}) {
                byte[] mine = mine(group, slot);
                if (mine == null || content != null) {
                    continue;
                }
                ECPrivateKey wrap = new ECPrivateKey(Arrays.copyOf(mine, 32));
                byte[] tag = tag(pub(wrap.publicKey())), my = myBundle(mine);
                for (int i = 0; content == null && i < thick.length; i += THICK) {
                    if (Arrays.equals(Arrays.copyOfRange(thick, i, i + 4), tag)) {
                        byte[] sealedSecret = Arrays.copyOfRange(thick, i + 4, i + 4 + Kem.SEALED);
                        byte[] secret = Kem.open(Arrays.copyOfRange(mine, 32 + BUNDLE, WRAP), sealedSecret);
                        content = openBox(wrap, my, secret, nonce, context, Arrays.copyOfRange(thick, i + 4 + Kem.SEALED, i + THICK));
                        if (content != null) {
                            store.put(pins + hex(pairId(sealedSecret)), concat(kemHash(my), secret));
                            paired = true;
                        }
                    }
                }
                for (int i = 0; content == null && i < thin.length; i += THIN) {
                    if (Arrays.equals(Arrays.copyOfRange(thin, i, i + 4), tag)) {
                        byte[] pair = store.get(pins + hex(Arrays.copyOfRange(thin, i + 4, i + 8)));
                        if (pair != null && pair.length == 64 && Arrays.equals(Arrays.copyOf(pair, 32), kemHash(my))) {
                            content = openBox(wrap, my, Arrays.copyOfRange(pair, 32, 64), nonce, context, Arrays.copyOfRange(thin, i + 8, i + THIN));
                        } else {
                            lost = true;
                        }
                    }
                }
            }
            if (content == null && lost && (store.get("g/" + group + "/dist/" + uuid(distribution)) == null
                    || senderKeys.loadSenderKey(new SignalProtocolAddress(name(key), 1), uuid(distribution)) == null)) {
                List<String> before = store.keys(held);
                for (String path : before.size() >= 8 ? before : new ArrayList<String>()) {
                    store.delete(path);
                }
                store.put(held + hex(distribution), concat(new byte[]{(byte) (linked ? 1 : 0)}, data));
            }
            if (content != null) {
                SenderKeyDistributionMessage message = new SenderKeyDistributionMessage(aes(Cipher.DECRYPT_MODE, content, nonce, sealed, context));
                UUID id = uuid(distribution);
                String path = "g/" + group + "/dist/" + id;
                byte[] owner = concat(ByteBuffer.allocate(8).putLong(from).array(), key);
                byte[] known = store.get(path);
                if (!message.getDistributionId().equals(id) || known != null && !Arrays.equals(known, owner)) {
                    return Kind.REJECTED;
                }
                SignalProtocolAddress sender = new SignalProtocolAddress(name(key), 1);
                if (known == null || senderKeys.loadSenderKey(sender, id) == null) {
                    new GroupSessionBuilder(senderKeys).process(sender, message);
                    store.put(path, owner);
                }
            }
            if (paired) {
                for (String path : store.keys(held)) {
                    byte[] waiting = store.get(path);
                    store.delete(path);
                    if (waiting != null) {
                        openHandout(group, from, Arrays.copyOfRange(waiting, 1, waiting.length), waiting[0] == 1, now, new Kind[1]);
                    }
                }
            }
            return Kind.SERVICE;
        } catch (Exception e) {
            return Kind.REJECTED;
        }
    }

    private static byte[] pairId(byte[] sealedSecret) {
        return Arrays.copyOf(sha(sealedSecret), 4);
    }

    private static byte[] boxKey(byte[] secret, byte[] bundle, byte[] nonce, byte[] context) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(concat("Cryptogram 2 envelope\0".getBytes(StandardCharsets.UTF_8), context, Arrays.copyOf(bundle, 104), nonce));
    }

    private static byte[] closeBox(byte[] bundle, byte[] secret, byte[] nonce, byte[] context, byte[] content) throws Exception {
        byte[] inner = publicKey(Arrays.copyOfRange(bundle, 40, 72)).seal(content, "Cryptogram handout", context);
        return aes(Cipher.ENCRYPT_MODE, boxKey(secret, bundle, nonce, context), nonce, inner, context);
    }

    private static byte[] openBox(ECPrivateKey wrap, byte[] bundle, byte[] secret, byte[] nonce, byte[] context, byte[] box) {
        try {
            return wrap.open(aes(Cipher.DECRYPT_MODE, boxKey(secret, bundle, nonce, context), nonce, box, context), "Cryptogram handout", context);
        } catch (Exception | AssertionError e) {
            return null;
        }
    }

    private String newest(long group, long from, String name) {
        for (int i = 0; i < 1000; i++) {
            byte[] next = store.get("newer/" + group + "/" + from + "/" + name);
            if (next == null || next.length != 16) {
                break;
            }
            name = hex(next);
        }
        return name;
    }

    private boolean replace(long group, long from, byte type, byte[] body, byte[] edit, String fresh, int messageId) {
        String dir = type == FILE ? "filetext/" : "text/", other = type == FILE ? "text/" : "filetext/";
        String chain = group + "/" + from + "/", before = newest(group, from, hex(Arrays.copyOf(edit, 16)));
        if (before.equals(fresh)) {
            return true;
        }
        byte[] last = store.get("first/" + chain + before);
        if (last != null && Arrays.equals(Arrays.copyOf(last, 16), Arrays.copyOf(edit, 16)) && ByteBuffer.wrap(edit).getInt(16) < ByteBuffer.wrap(last).getInt(16)) {
            store.delete(dir + fresh);
            store.put("newer/" + chain + fresh, bytes(before));
            return true;
        }
        if (exists(other + before)) {
            return false;
        }
        byte[] known = store.get(dir + before);
        if (known != null) {
            ByteBuffer in = ByteBuffer.wrap(known);
            long knownGroup = in.getLong(), knownFrom = in.getLong();
            int knownId = Math.abs(in.getInt());
            if (knownGroup != group || knownFrom != from || knownId > 0 && messageId > 0 && knownId != messageId
                    || type == FILE && !FileCrypto.sameFile(Arrays.copyOfRange(known, 20, known.length), body)) {
                return false;
            }
            store.delete(dir + before);
        }
        store.put("newer/" + chain + before, bytes(fresh));
        store.put("first/" + chain + fresh, edit);
        return true;
    }

    private static byte[] bytes(String name) {
        byte[] out = new byte[name.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(name.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private Result receiveText(long group, long from, int messageId, boolean forwarded, String text, long editedAt) throws Exception {
        String own = textName(text), name = forwarded ? own : newest(group, from, own), path = "text/" + name;
        byte[] saved = store.get(path);
        byte savedType = TEXT;
        if (saved == null) {
            saved = store.get("file" + path);
            savedType = FILE;
        }
        if (saved == null && !name.equals(own)) {
            return new Result(Kind.REJECTED, null);
        }
        if (saved != null) {
            ByteBuffer in = ByteBuffer.wrap(saved);
            long savedGroup = in.getLong(), savedFrom = in.getLong();
            int savedId = in.getInt();
            if (!forwarded && (savedGroup != group || savedFrom != from
                    || savedId > 0 && messageId > 0 && savedId != messageId)) {
                return new Result(Kind.REJECTED, null);
            }
            if (!forwarded && savedId == 0 && messageId > 0 && from == me) {
                store.put((savedType == FILE ? "file" : "") + path, ByteBuffer.wrap(saved.clone()).putInt(16, -messageId).array());
            }
            Result known = Result.opened(savedType, Arrays.copyOfRange(saved, 20, saved.length));
            byte[] edit = forwarded || messageId <= 0 || from != me ? null : store.get("editing/" + group + "/" + name);
            if (edit != null) {
                final byte type = savedType;
                final byte[] body = known.file;
                store.transaction(() -> {
                    replace(group, from, type, body, edit, name, messageId);
                    store.delete("editing/" + group + "/" + name);
                });
                if (exists("newer/" + group + "/" + from + "/" + name)) {
                    return receiveText(group, from, messageId, false, text, editedAt);
                }
                known.edited = true;
            }
            return known;
        }
        if (forwarded) {
            return new Result(Kind.NO_KEY, null);
        }
        byte[] data = Base62.decode(text, PREFIX.length() + 1);
        if (data == null) {
            return new Result(Kind.REJECTED, null);
        }
        byte[] owner = store.get("g/" + group + "/dist/" + new SenderKeyMessage(data).getDistributionId());
        if (owner == null) {
            return new Result(Kind.NO_KEY, null);
        }
        if (ByteBuffer.wrap(owner).getLong() != from || !trusted(group, from, Arrays.copyOfRange(owner, 8, 40))) {
            return new Result(Kind.REJECTED, null);
        }
        byte[] key = Arrays.copyOfRange(owner, 8, 40);
        Kind heard = heard(group, from, key, messageId);
        if (heard != Kind.TEXT) {
            return new Result(heard, null);
        }
        boolean closed = !live(group, from, key) && exists("g/" + group + "/cut/" + from + "/" + name(key));
        if (closed && editedAt > 0 && editedAt > ended(group, from, key)) {
            return new Result(Kind.REJECTED, null);
        }
        Result[] result = {new Result(Kind.REJECTED, null)};
        Runnable open = () -> {
            byte type;
            byte[] body, edit;
            try {
                byte[] plain = new GroupCipher(senderKeys, new SignalProtocolAddress(name(key), 1)).decrypt(data);
                ByteBuffer in = ByteBuffer.wrap(plain);
                type = in.get();
                if (type != TEXT && type != FILE || in.getLong() != wire(group) || in.getLong() != from) {
                    return;
                }
                body = bytes(in, in.getShort());
                edit = in.remaining() > 20 && in.get() == EDIT ? bytes(in, 20) : null;
            } catch (NoSessionException e) {
                result[0] = new Result(Kind.NO_KEY, null);
                return;
            } catch (DuplicateMessageException e) {
                return;
            } catch (Exception e) {
                return;
            }
            if (edit != null && (closed && editedAt <= 0 || !replace(group, from, type, body, edit, name, messageId)) || exists("newer/" + group + "/" + from + "/" + name)) {
                return;
            }
            store.put((type == FILE ? "file" : "") + path, concat(ByteBuffer.allocate(20).putLong(group).putLong(from).putInt(messageId).array(), body));
            result[0] = Result.opened(type, body);
            result[0].edited = edit != null;
        };
        try {
            store.transaction(open);
        } catch (RuntimeException e) {
            return new Result(Kind.NO_KEY, null);
        }
        return exists("newer/" + group + "/" + from + "/" + name) ? receiveText(group, from, messageId, false, text, editedAt) : result[0];
    }

    public synchronized List<Outgoing> prepare(long group, Collection<Long> participants, long now) throws NobodyException {
        return prepare(group, participants, now, 0);
    }

    private void noticeReturn(long group, long user, byte[] record, boolean here) {
        String left = "g/" + group + "/left/" + user, notice = "g/" + group + "/notice/" + user;
        boolean away = exists(left);
        if (!here && !away) {
            store.put(left, new byte[]{1});
        } else if (here && away) {
            if (!exists(notice)) {
                store.put(notice, concat(new byte[]{NEW_PERSON}, rootOf(record)));
            }
            store.delete(left);
        }
    }

    static long maxAge(long autoDelete) {
        return autoDelete <= 0 ? ROTATE_SENDER_KEY_SEC : Math.max(3600, Math.min(ROTATE_SENDER_KEY_SEC, autoDelete / 4));
    }

    public synchronized List<Outgoing> prepare(long group, Collection<Long> participants, long now, long autoDelete) throws NobodyException {
        Set<Long> inGroup = new LinkedHashSet<>(participants);
        Map<String, byte[]> readers = new HashMap<>(), kems = new HashMap<>();
        Set<String> own = new LinkedHashSet<>();
        List<byte[]> direct = new ArrayList<>(), directLinked = new ArrayList<>();
        for (String path : store.keys("g/" + group + "/dev/")) {
            byte[] record = store.get(path);
            long user = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
            if (group < 0 && user != me && record != null) {
                noticeReturn(group, user, record, inGroup.contains(user));
            }
            for (byte[] entry : usable(group, user, record, inGroup)) {
                String reader = name(entryKey(entry));
                byte[] kem = kem(group, user, entryBundle(entry));
                readers.put(reader, entryBundle(entry));
                kems.put(reader, kem);
                if (user == me) {
                    own.add(reader);
                }
                if (ByteBuffer.wrap(entry).getLong() == 0) {
                    (linked(entry) ? directLinked : direct).add(concat(Arrays.copyOfRange(entry, 8, entry.length), kem));
                }
            }
        }
        if (readers.size() == own.size()) {
            startWaiting(group, inGroup, now, readers.keySet());
            if (readers.isEmpty()) {
                return drops(group);
            }
        }
        List<Outgoing> out = drops(group);
        byte[] mine = mine(group, "/wrap");
        if (mine == null) {
            throw new IllegalStateException("not joined");
        }
        if (now - created(myBundle(mine)) > ROTATE_WRAP_KEY_SEC) {
            out.add(new Outgoing(join(group, now), null, null));
            mine = mine(group, "/wrap");
        }
        byte[] myBundle = myBundle(mine);

        byte[] told = store.get("g/" + group + "/newcomer");
        if (told != null) {
            int before = out.size();
            if (group < 0 && direct.size() + directLinked.size() > 1) {
                directory(out, "E", directLinked, told);
                directory(out, "D", direct, told);
            }
            if (out.size() == before) {
                store.delete("g/" + group + "/newcomer");
            }
        }

        byte[] state = store.get("g/" + group + "/out"), expired = null;
        byte[] early = early(group, state);
        Set<String> have = new LinkedHashSet<>();
        if (state != null) {
            for (int i = 28; i < state.length; i += 16) {
                have.add(hex(Arrays.copyOfRange(state, i, i + 16)));
            }
            ByteBuffer in = ByteBuffer.wrap(state);
            in.position(16);
            long age = now - in.getLong();
            boolean lost = !have.isEmpty() && senderKeys.loadSenderKey(new SignalProtocolAddress(myName(), 1), uuid(Arrays.copyOf(state, 16))) == null;
            boolean fresh = !have.isEmpty() && store.get("g/" + group + "/fresh") != null;
            if (early == null && (lost || fresh || age > maxAge(autoDelete) || age < -86400 || in.getInt() >= ROTATE_AFTER_MESSAGES) || !readers.keySet().containsAll(have)) {
                expired = state;
                state = null;
                have.clear();
            }
        }
        if (state == null) {
            byte[] id = new byte[16];
            random.nextBytes(id);
            state = ByteBuffer.allocate(28).put(id).putLong(now).putInt(0).array();
            store.put("g/" + group + "/out", state);
            store.delete("g/" + group + "/fresh");
            if (expired != null) {
                store.delete("sk/" + myName() + "/" + uuid(Arrays.copyOf(expired, 16)));
            }
        }
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : readers.entrySet()) {
            if (!have.contains(e.getKey())) {
                missing.add(e.getKey());
            }
        }
        if (missing.isEmpty()) {
            store.delete("g/" + group + "/greet");
            return out;
        }
        try {
            byte[] distribution = Arrays.copyOf(state, 16);
            byte[] key = myKey(), cert = store.get("mycert");
            byte[] head = cert == null ? myBundle : concat(myBundle, cert);
            byte[] context = context(group, key, distribution);
            byte[] message = early != null ? early : new GroupSessionBuilder(senderKeys).create(new SignalProtocolAddress(myName(), 1), uuid(distribution)).serialize();
            boolean big = readers.size() > SMALL && autoDelete <= 0;
            long sent = sent(group);
            if (big && sent < 0) {
                store.put("g/" + group + "/sent", new byte[8]);
                sent = 0;
            }
            byte[] kem = Kem.publicKey(Arrays.copyOfRange(mine, 32 + BUNDLE, WRAP));
            while (!missing.isEmpty()) {
                byte[] content = new byte[32], nonce = new byte[12];
                random.nextBytes(content);
                random.nextBytes(nonce);
                byte[] sealed = aes(Cipher.ENCRYPT_MODE, content, nonce, message, context);
                byte[] start = concat(head, new byte[]{(byte) (kem == null ? 0 : 1)}, kem == null ? new byte[0] : kem, distribution, nonce,
                        ByteBuffer.allocate(2).putShort((short) sealed.length).array(), sealed);
                int left = MAX_BYTES - start.length - 1 - 64;
                List<byte[]> thick = new ArrayList<>(), thin = new ArrayList<>(), names = new ArrayList<>();
                Map<String, byte[]> pairs = new HashMap<>();
                boolean peers = false;
                while (!missing.isEmpty() && left >= THIN) {
                    String reader = missing.get(missing.size() - 1);
                    byte[] bundle = readers.get(reader), pair = big ? pair(group, reader, bundle, sent, now) : null;
                    if (pair == null && left < THICK) {
                        break;
                    }
                    missing.remove(missing.size() - 1);
                    try {
                        byte[] tag = tag(Arrays.copyOfRange(bundle, 40, 72));
                        if (pair != null) {
                            thin.add(concat(tag, Arrays.copyOfRange(pair, 80, 84), closeBox(bundle, Arrays.copyOfRange(pair, 48, 80), nonce, context, content)));
                            left -= THIN;
                        } else {
                            byte[][] secret = Kem.seal(kems.get(reader), random);
                            thick.add(concat(tag, secret[0], closeBox(bundle, secret[1], nonce, context, content)));
                            left -= THICK;
                            if (big) {
                                pairs.put(reader, ByteBuffer.allocate(PAIR).put(kemHash(bundle)).putLong(now).putLong(sent).put(secret[1]).put(pairId(secret[0])).array());
                            }
                        }
                    } catch (Exception | AssertionError e) {
                        continue;
                    }
                    peers |= !own.contains(reader);
                    names.add(Arrays.copyOf(sha(identityOf(bundle)), 16));
                }
                if (names.isEmpty()) {
                    continue;
                }
                byte[] body = concat(start, new byte[]{(byte) thick.size()}, concat(thick.toArray(new byte[0][])), concat(thin.toArray(new byte[0][])));
                byte[] signature = identity.getPrivateKey().calculateSignature(signedPart("handout", group, body));
                Outgoing handout = new Outgoing(PREFIX + (cert == null ? "K" : "L") + Base62.encode(concat(body, signature)), names, uuid(distribution));
                handout.peers = peers;
                handout.pairs = pairs;
                out.add(handout);
                kem = null;
            }
            if (kem != null) {
                store.delete("g/" + group + "/greet");
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    private long sent(long group) {
        byte[] sent = store.get("g/" + group + "/sent");
        return sent == null || sent.length != 8 ? -1 : ByteBuffer.wrap(sent).getLong();
    }

    private byte[] pair(long group, String reader, byte[] bundle, long sent, long now) {
        byte[] pair = store.get("g/" + group + "/pout/" + reader);
        if (pair == null || pair.length != PAIR || !Arrays.equals(Arrays.copyOf(pair, 32), kemHash(bundle))) {
            return null;
        }
        long age = now - ByteBuffer.wrap(pair).getLong(32), messages = sent - ByteBuffer.wrap(pair).getLong(40);
        return age < 0 || age > PAIR_SEC || messages < 0 || messages > PAIR_MESSAGES ? null : pair;
    }

    private static void directory(List<Outgoing> out, String type, List<byte[]> bundles, byte[] told) {
        Set<String> done = new LinkedHashSet<>();
        for (int i = 1; i + 16 <= told.length; i += 16) {
            done.add(hex(Arrays.copyOfRange(told, i, i + 16)));
        }
        List<byte[]> left = new ArrayList<>();
        for (byte[] bundle : bundles) {
            if (!done.contains(hex(Arrays.copyOfRange(bundle, 72, 88)))) {
                left.add(bundle);
            }
        }
        for (int i = 0; i < left.size(); i += BUNDLES_PER_DIRECTORY) {
            List<byte[]> part = left.subList(i, Math.min(left.size(), i + BUNDLES_PER_DIRECTORY));
            Outgoing message = new Outgoing(PREFIX + type + Base62.encode(concat(part.toArray(new byte[0][]))), null, null);
            message.told = new byte[0];
            for (byte[] bundle : part) {
                message.told = concat(message.told, Arrays.copyOfRange(bundle, 72, 88));
            }
            out.add(message);
        }
    }

    public synchronized void delivered(long group, Outgoing message) {
        announced(group, message.text);
        if (message.recipients == null) {
            char type = message.text.charAt(PREFIX.length());
            if (message.told != null) {
                byte[] told = store.get("g/" + group + "/newcomer");
                if (told != null) {
                    store.put("g/" + group + "/newcomer", concat(told, message.told));
                }
            } else if (type == 'X') {
                byte[] drop = Base62.decode(message.text, PREFIX.length() + 1);
                store.delete("g/" + group + "/drop/" + name(Arrays.copyOfRange(drop, 32, 64)));
            }
            return;
        }
        byte[] state = store.get("g/" + group + "/out");
        if (state != null && uuid(Arrays.copyOf(state, 16)).equals(message.distribution)) {
            store.transaction(() -> {
                store.put("g/" + group + "/out", concat(state, concat(message.recipients.toArray(new byte[0][]))));
                for (Map.Entry<String, byte[]> pair : message.pairs.entrySet()) {
                    store.put("g/" + group + "/pout/" + pair.getKey(), pair.getValue());
                }
                if (message.peers) {
                    store.delete("g/" + group + "/early");
                }
                store.delete("g/" + group + "/greet");
            });
        }
    }

    private void startWaiting(long group, Set<Long> inGroup, long now, Set<String> readers) throws NobodyException {
        if (group <= 0 || group == me || !inGroup.contains(group)
                || exists("g/" + group + "/pending/" + group)) {
            throw new NobodyException();
        }
        if (!isJoined(group)) {
            throw new IllegalStateException("not joined");
        }
        byte[] state = store.get("g/" + group + "/out");
        boolean left = false;
        for (int i = 28; state != null && i < state.length; i += 16) {
            left |= !readers.contains(hex(Arrays.copyOfRange(state, i, i + 16)));
        }
        if (!left && early(group, state) != null) {
            if (ByteBuffer.wrap(state).getInt(24) >= ROTATE_AFTER_MESSAGES) {
                throw new NobodyException();
            }
            return;
        }
        store.transaction(() -> {
            byte[] id = new byte[16];
            random.nextBytes(id);
            byte[] message = new GroupSessionBuilder(senderKeys).create(new SignalProtocolAddress(myName(), 1), uuid(id)).serialize();
            store.put("g/" + group + "/out", ByteBuffer.allocate(28).put(id).putLong(now).putInt(0).array());
            store.put("g/" + group + "/early", concat(id, message));
            if (state != null) {
                store.delete("sk/" + myName() + "/" + uuid(Arrays.copyOf(state, 16)));
            }
        });
    }

    private byte[] early(long group, byte[] state) {
        byte[] early = state == null ? null : store.get("g/" + group + "/early");
        return early == null || !Arrays.equals(Arrays.copyOf(early, 16), Arrays.copyOf(state, 16)) ? null : Arrays.copyOfRange(early, 16, early.length);
    }

    public synchronized boolean isWaiting(long group) {
        return early(group, store.get("g/" + group + "/out")) != null;
    }

    public synchronized boolean canHandOut(long group) {
        if (group < 0) {
            if (!isJoined(group) || store.get("g/" + group + "/greet") == null) {
                return false;
            }
            for (String path : store.keys("g/" + group + "/notice/")) {
                if (isKeyChange(store.get(path))) {
                    return false;
                }
            }
            return true;
        }
        String notice = "g/" + group + "/notice/" + group;
        if (!isJoined(group) || exists(notice) && isKeyChange(store.get(notice)) || exists("g/" + group + "/pending/" + group)) {
            return false;
        }
        return store.get("g/" + group + "/greet") != null || isWaiting(group)
                && !usable(group, group, store.get("g/" + group + "/dev/" + group), java.util.Collections.singleton(group)).isEmpty();
    }

    private boolean exists(String path) {
        return store.keys(path).contains(path);
    }

    private static boolean isKeyChange(byte[] notice) {
        return notice == null || notice.length != 33;
    }

    static int noticeKind(String notice) {
        return notice.length() != 66 ? NEW_KEY : notice.startsWith("01") ? NEW_PHONE : NEW_PERSON;
    }

    public synchronized List<Long> waitingChats() {
        List<Long> result = new ArrayList<>();
        for (String key : store.keys("g/")) {
            if (key.endsWith("/early")) {
                result.add(Long.parseLong(key.substring(2, key.length() - "/early".length())));
            }
        }
        return result;
    }

    public synchronized List<Long> chatsToGreet() {
        List<Long> result = new ArrayList<>();
        for (String key : store.keys("g/")) {
            if (key.endsWith("/greet")) {
                result.add(Long.parseLong(key.substring(2, key.length() - "/greet".length())));
            }
        }
        return result;
    }

    synchronized void stopWaiting() {
        for (long group : waitingChats()) {
            store.delete("g/" + group + "/early");
        }
    }

    public String encrypt(long group, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("too long");
        }
        return seal(group, TEXT, body, null);
    }

    public synchronized String encryptEdit(long group, String before, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("too long");
        }
        return seal(group, TEXT, body, nextEdit(group, before));
    }

    public synchronized String encryptFileEdit(long group, String before, byte[] info) {
        if (info.length > MAX_FILE_EDIT) {
            throw new IllegalArgumentException("too long");
        }
        return seal(group, FILE, info, nextEdit(group, before));
    }

    private byte[] nextEdit(long group, String before) {
        byte[] last = store.get("first/" + group + "/" + me + "/" + newest(group, me, textName(before)));
        return last == null ? Arrays.copyOf(bytes(textName(before)), 20)
                : ByteBuffer.wrap(last.clone()).putInt(16, ByteBuffer.wrap(last).getInt(16) + 1).array();
    }

    synchronized void dropEdit(long group, String text) {
        String name = textName(text);
        store.transaction(() -> {
            if (exists("editing/" + group + "/" + name)) {
                store.delete("text/" + name);
                store.delete("filetext/" + name);
                store.delete("editing/" + group + "/" + name);
            }
        });
    }

    public String encryptFile(long group, byte[] info) {
        if (info.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("too long");
        }
        String result = seal(group, FILE, info, null);
        if (result.length() > MAX_CAPTION) {
            throw new IllegalStateException("too long: " + result.length());
        }
        return result;
    }

    private static byte[] safeName(byte[] key) {
        return Arrays.copyOf(sha(concat("Cryptogram safe key".getBytes(StandardCharsets.UTF_8), key)), 8);
    }

    static boolean isSafeKey(String key) {
        return key.startsWith("safe/");
    }

    public synchronized boolean hasSafe() {
        return !store.keys("safe/").isEmpty();
    }

    synchronized byte[] safeKey() {
        byte[] current = store.get("safecurrent");
        byte[] key = current == null ? null : store.get("safe/" + new String(current, StandardCharsets.UTF_8));
        if (key != null) {
            return key;
        }
        byte[][] result = new byte[1][];
        store.transaction(() -> {
            List<String> known = new ArrayList<>(store.keys("safe/"));
            java.util.Collections.sort(known);
            if (known.isEmpty()) {
                result[0] = new byte[32];
                random.nextBytes(result[0]);
                store.put("safe/" + hex(safeName(result[0])), result[0]);
                store.put("flag/safe_new", new byte[]{1});
            } else {
                result[0] = store.get(known.get(0));
            }
            store.put("safecurrent", hex(safeName(result[0])).getBytes(StandardCharsets.UTF_8));
        });
        return result[0];
    }

    private byte[] safeContext(byte[] name) {
        return concat("Cryptogram safe".getBytes(StandardCharsets.UTF_8), ByteBuffer.allocate(8).putLong(me).array(), name);
    }

    private String sealSafe(byte type, byte[] body) {
        byte[] key = safeKey(), name = safeName(key), nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] plain = ByteBuffer.allocate((3 + body.length + 31) / 32 * 32).put(type).putShort((short) body.length).put(body).array();
        try {
            return PREFIX + "S" + Base62.encode(concat(name, nonce, aes(Cipher.ENCRYPT_MODE, key, nonce, plain, safeContext(name))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Result openSafe(String text) {
        byte[] data = Base62.decode(text, PREFIX.length() + 1);
        if (data == null || data.length < 8 + 12 + 32 + 16) {
            return new Result(Kind.REJECTED, null);
        }
        byte[] name = Arrays.copyOf(data, 8);
        byte[] key = store.get("safe/" + hex(name));
        if (key == null) {
            return new Result(Kind.NO_KEY, null);
        }
        try {
            ByteBuffer in = ByteBuffer.wrap(aes(Cipher.DECRYPT_MODE, key, Arrays.copyOfRange(data, 8, 20), Arrays.copyOfRange(data, 20, data.length), safeContext(name)));
            byte type = in.get();
            if (type != TEXT && type != FILE) {
                return new Result(Kind.REJECTED, null);
            }
            return Result.opened(type, bytes(in, in.getShort()));
        } catch (Exception e) {
            return new Result(Kind.REJECTED, null);
        }
    }

    private synchronized String seal(long group, byte type, byte[] body, byte[] edit) {
        if (group == me) {
            return sealSafe(type, body);
        }
        String[] result = new String[1];
        store.transaction(() -> {
            byte[] state = store.get("g/" + group + "/out");
            if (state == null || state.length <= 28 && early(group, state) == null) {
                throw new IllegalStateException("nobody has our key");
            }
            ByteBuffer plain = ByteBuffer.allocate((19 + body.length + (edit == null ? 0 : 21) + 31) / 32 * 32);
            plain.put(type).putLong(wire(group)).putLong(me).putShort((short) body.length).put(body);
            if (edit != null) {
                plain.put(EDIT).put(edit);
            }
            try {
                byte[] sealed = new GroupCipher(senderKeys, new SignalProtocolAddress(myName(), 1)).encrypt(uuid(Arrays.copyOf(state, 16)), plain.array()).serialize();
                result[0] = PREFIX + "M" + Base62.encode(sealed);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            ByteBuffer.wrap(state).putInt(24, ByteBuffer.wrap(state).getInt(24) + 1);
            store.put("g/" + group + "/out", state);
            long sent = sent(group);
            if (sent >= 0) {
                store.put("g/" + group + "/sent", ByteBuffer.allocate(8).putLong(sent + 1).array());
            }
            store.put((type == FILE ? "filetext/" : "text/") + name(sha(result[0].getBytes(StandardCharsets.UTF_8))),
                    concat(ByteBuffer.allocate(20).putLong(group).putLong(me).putInt(0).array(), body));
            if (edit != null) {
                store.put("editing/" + group + "/" + textName(result[0]), edit);
            }
        });
        return result[0];
    }

    public static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        int from = 0;
        while (from < text.length()) {
            int to = from, bytes = 0, soft = -1;
            while (to < text.length()) {
                int cp = text.codePointAt(to);
                int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
                if (bytes + size > MAX_TEXT_BYTES) {
                    break;
                }
                bytes += size;
                to += Character.charCount(cp);
                if (cp == '\n' || cp == ' ') {
                    soft = to;
                }
            }
            if (to < text.length() && soft > from + (to - from) / 2) {
                to = soft;
            }
            parts.add(text.substring(from, to));
            from = to;
        }
        return parts;
    }

    private List<byte[]> usable(long group, long user, byte[] record, Set<Long> inGroup) {
        List<byte[]> result = new ArrayList<>();
        if (record == null || !inGroup.contains(user) || exists("g/" + group + "/pending/" + user) || user == me && !Arrays.equals(rootOf(record), myRoot())) {
            return result;
        }
        for (byte[] entry : entries(record)) {
            if (created(entryBundle(entry)) > 0 && (!relayed(entry) || inGroup.contains(ByteBuffer.wrap(entry).getLong()))
                    && !gone(user, entryKey(entry), entryCert(entry)) && !Arrays.equals(entryKey(entry), myKey())
                    && kem(group, user, entryBundle(entry)) != null) {
                result.add(entry);
            }
        }
        return result;
    }

    public synchronized List<Member> members(long group, Collection<Long> participants) {
        Set<Long> inGroup = new LinkedHashSet<>(participants);
        Set<Long> users = new LinkedHashSet<>();
        for (String dir : new String[]{"/dev/", "/pending/"}) {
            for (String path : store.keys("g/" + group + dir)) {
                users.add(Long.parseLong(path.substring(path.lastIndexOf('/') + 1)));
            }
        }
        List<Member> result = new ArrayList<>();
        users.remove(me);
        for (long user : users) {
            byte[] record = store.get("g/" + group + "/dev/" + user);
            boolean blocked = store.get("g/" + group + "/pending/" + user) != null;
            List<byte[]> phones = usable(group, user, record, inGroup);
            if (!blocked && phones.isEmpty() || !inGroup.contains(user)) {
                continue;
            }
            Member m = new Member();
            m.userId = user;
            m.blocked = blocked;
            m.phones = phones.size();
            m.relayedBy = record == null || newest(record) >= 0 ? 0 : ByteBuffer.wrap(record).getLong();
            m.verified = !blocked && record != null && Arrays.equals(store.get("verified/" + user), rootOf(record));
            result.add(m);
        }
        return result;
    }

    public synchronized String safetyNumber(long group, long user) {
        byte[] bundle = latest(group, user);
        if (bundle == null) {
            return null;
        }
        try {
            return new NumericFingerprintGenerator(5200).createFor(2,
                    ByteBuffer.allocate(8).putLong(me).array(), new IdentityKey(publicKey(myRoot())),
                    ByteBuffer.allocate(8).putLong(user).array(), new IdentityKey(publicKey(identityOf(bundle)))).getDisplayableFingerprint().getDisplayText();
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized void verify(long group, long user, String shownNumber) {
        if (shownNumber == null || !shownNumber.equals(safetyNumber(group, user))) {
            return;
        }
        store.transaction(() -> {
            store.put("verified/" + user, identityOf(latest(group, user)));
            store.delete("g/" + group + "/notice/" + user);
            byte[] pending = store.get("g/" + group + "/pending/" + user);
            if (pending != null) {
                saveDevice(group, user, pending);
                store.put("g/" + group + "/newcomer", new byte[]{1});
            }
            distrustOthers(user, store.get("verified/" + user));
        });
    }

    public synchronized Map<Long, String> changedKeys(long group) {
        Map<Long, String> result = new java.util.TreeMap<>();
        for (String path : store.keys("g/" + group + "/notice/")) {
            byte[] key = store.get(path);
            result.put(Long.parseLong(path.substring(path.lastIndexOf('/') + 1)), key == null ? "" : hex(key));
        }
        return result;
    }

    public synchronized void seenChanged(long group, Map<Long, String> shown) {
        Map<Long, String> now = changedKeys(group);
        for (Map.Entry<Long, String> e : shown.entrySet()) {
            if (e.getValue().equals(now.get(e.getKey()))) {
                store.delete("g/" + group + "/notice/" + e.getKey());
            }
        }
    }

    private byte[] latest(long group, long user) {
        byte[] record = store.get("g/" + group + "/pending/" + user);
        if (record == null) {
            record = store.get("g/" + group + "/dev/" + user);
        }
        return record == null ? null : Arrays.copyOfRange(record, 8, record.length);
    }

    private static final Pattern PORTABLE = Pattern.compile("(file)?text/[0-9a-f]{32}|verified/[0-9]+|sk/[0-9a-f]{32}/[0-9a-f-]{36}|safe/[0-9a-f]{16}"
            + "|(newer|first)/-?[0-9]+/[0-9]+/[0-9a-f]{32}|gone/[0-9]+/[0-9a-f]{32}|g/-?[0-9]+/(dev/[0-9]+|floor/[0-9]+|seen/[0-9]+/[0-9a-f]{32}|kem/[0-9]+/[0-9a-f]{32}|dist/[0-9a-f-]{36})|note/[1-9][0-9]{0,17}");

    static boolean isText(String key) {
        return key.startsWith("text/") || key.startsWith("filetext/");
    }

    private boolean portable(String key) {
        return PORTABLE.matcher(key).matches() && !key.startsWith("sk/" + myName() + "/") && !key.endsWith("/dev/" + me) && !key.contains("/kem/" + me + "/");
    }

    void exportTo(Backup.Sink sink) throws Exception {
        List<String> damaged = new ArrayList<>();
        for (String prefix : new String[]{"safe/", "sk/", "g/", "gone/", "verified/", "newer/", "first/", "note/", "text/", "filetext/"}) {
            for (String key : store.keys(prefix)) {
                if (portable(key)) {
                    byte[] value = store.get(key);
                    if (value != null) {
                        if (isText(key) && value.length >= 20 && ByteBuffer.wrap(value).getInt(16) < 0) {
                            ByteBuffer.wrap(value).putInt(16, 0);
                        }
                        sink.entry(key, value);
                    } else if (store.keys(key).contains(key) && store.get(key) == null) {
                        damaged.add(key);
                    }
                }
            }
        }
        if (!damaged.isEmpty()) {
            throw new DamagedException(damaged);
        }
    }

    static final class DamagedException extends Exception {
        final List<String> keys;
        DamagedException(List<String> keys) { super("damaged values: " + keys.size()); this.keys = keys; }
    }

    synchronized void dropDamaged(Collection<String> keys) {
        for (String key : keys) {
            if (store.get(key) == null) {
                store.delete(key);
            }
        }
    }

    synchronized int importAll(Map<String, byte[]> entries) {
        int[] added = new int[1];
        store.transaction(() -> {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String key = e.getKey();
                byte[] value = e.getValue();
                if (key.startsWith("gone/") && portable(key) && value.length == 4 && store.get(key) != null
                        && (ByteBuffer.wrap(store.get(key)).getInt() & 0xffffffffL) < (ByteBuffer.wrap(value).getInt() & 0xffffffffL)) {
                    store.put(key, value);
                    continue;
                }
                if (!portable(key) || store.get(key) != null) {
                    continue;
                }
                if (isText(key)) {
                    if (value.length < 20 || exists("newer/" + ByteBuffer.wrap(value).getLong() + "/" + ByteBuffer.wrap(value).getLong(8) + "/" + key.substring(key.indexOf('/') + 1))) {
                        continue;
                    }
                    added[0]++;
                } else if (isSafeKey(key)) {
                    if (value.length != 32 || !key.equals("safe/" + hex(safeName(value)))) {
                        continue;
                    }
                } else if (key.startsWith("verified/")) {
                    if (value.length != 32) {
                        continue;
                    }
                    store.put(key, value);
                    distrustOthers(Long.parseLong(key.substring("verified/".length())), value);
                    continue;
                } else if (key.contains("/kem/")) {
                    if (value.length != Kem.PUBLIC || !key.endsWith("/" + name(value))) {
                        continue;
                    }
                } else if (key.contains("/dev/")) {
                    if (isOld(value) && ByteBuffer.wrap(value).getLong(8) == Long.parseLong(key.substring(key.lastIndexOf('/') + 1))
                            && !newRoot(key, Arrays.copyOfRange(value, 16, 48))) {
                        keepOld(key, value);
                        continue;
                    }
                    byte[] verified = store.get("verified/" + key.substring(key.lastIndexOf('/') + 1));
                    if (!wellFormed(value) || verified != null && !Arrays.equals(verified, identityOf(Arrays.copyOfRange(value, 8, value.length)))) {
                        continue;
                    }
                }
                if (key.startsWith("gone/") && value.length != 4 || key.contains("/floor/") && value.length != 8 || key.startsWith("newer/") && value.length != 16 || key.startsWith("first/") && value.length != 20
                        || isNote(key) && value.length > MAX_NOTE) {
                    continue;
                }
                store.put(key, value);
            }
        });
        return added[0];
    }

    private boolean newRoot(String path, byte[] root) {
        byte[] verified = store.get("verified/" + path.substring(path.lastIndexOf('/') + 1));
        return verified != null && !Arrays.equals(verified, root);
    }

    private void distrustOthers(long user, byte[] verified) {
        for (String path : store.keys("g/")) {
            if (path.endsWith("/dev/" + user)) {
                byte[] record = store.get(path);
                if (record != null && !Arrays.equals(verified, identityOf(Arrays.copyOfRange(record, 8, record.length)))) {
                    String pending = path.replace("/dev/", "/pending/");
                    if (store.get(pending) == null) {
                        store.put(pending, record);
                    }
                    store.delete(path);
                }
            }
        }
    }

    synchronized void compact() {
        store.compact();
    }

    private static final int MAX_NOTE = 4096;

    private static boolean isNote(String key) {
        return key.startsWith("note/");
    }

    byte[] note(long user) {
        return store.get("note/" + user);
    }

    synchronized void setNote(long user, byte[] value) {
        if (value == null) {
            store.delete("note/" + user);
        } else if (value.length > MAX_NOTE) {
            throw new IllegalArgumentException("too long");
        } else {
            store.put("note/" + user, value);
        }
    }

    List<Long> notes() {
        List<Long> users = new ArrayList<>();
        for (String key : store.keys("note/")) {
            if (PORTABLE.matcher(key).matches()) {
                users.add(Long.parseLong(key.substring("note/".length())));
            }
        }
        return users;
    }

    static String newsName(String key, byte[] value) {
        return isNote(key) && value != null ? key + "/" + name(value) : key;
    }

    static boolean isNews(String key) {
        return isText(key) || isSafeKey(key) || isNote(key) || key.startsWith("g/") && key.contains("/dist/");
    }

    static String mark(Collection<String> texts) {
        java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        for (String key : new java.util.TreeSet<>(texts)) {
            digest.update((key + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return hex(digest.digest());
    }

    String markTexts() {
        List<String> texts = new ArrayList<>(store.keys("text/"));
        texts.addAll(store.keys("filetext/"));
        texts.addAll(store.keys("safe/"));
        for (String key : store.keys("note/")) {
            texts.add(newsName(key, store.get(key)));
        }
        for (String key : store.keys("g/")) {
            if (isNews(key)) {
                texts.add(key);
            }
        }
        return mark(texts);
    }

    int countTexts() {
        return store.keys("text/").size() + store.keys("filetext/").size();
    }

    synchronized void deleteTexts(Collection<String> keys) {
        store.transaction(() -> {
            for (String key : keys) {
                if (isText(key) || isSafeKey(key)) {
                    store.delete(key);
                }
            }
        });
    }

    private void addVersions(Set<String> names) {
        List<String[]> edits = new ArrayList<>();
        for (String dir : new String[]{"first/", "editing/"}) {
            for (String key : store.keys(dir)) {
                byte[] edit = store.get(key);
                if (edit != null && edit.length == 20) {
                    edits.add(new String[]{key.substring(key.lastIndexOf('/') + 1), hex(Arrays.copyOf(edit, 16)), key});
                }
            }
        }
        for (int before = 0; before != names.size(); ) {
            before = names.size();
            for (String[] edit : edits) {
                if (names.contains(edit[0]) || names.contains(edit[1])) {
                    names.add(edit[0]);
                    names.add(edit[1]);
                }
            }
        }
        for (String[] edit : edits) {
            if (edit[2].startsWith("editing/") && names.contains(edit[0])) {
                store.delete(edit[2]);
            }
        }
    }

    synchronized List<byte[]> forget(Collection<String> messages) {
        List<byte[]> files = new ArrayList<>();
        Set<String> names = new HashSet<>();
        store.transaction(() -> {
            for (String text : messages) {
                if (!isMessage(text)) {
                    continue;
                }
                if (isSafe(text)) {
                    Result note = openSafe(text);
                    if (note.file != null) {
                        files.add(note.file);
                    }
                    continue;
                }
                names.add(textName(text));
            }
            if (!names.isEmpty()) {
                addVersions(names);
            }
            for (String name : names) {
                byte[] file = store.get("filetext/" + name);
                if (file != null && file.length > 20) {
                    files.add(Arrays.copyOfRange(file, 20, file.length));
                }
                store.delete("text/" + name);
                store.delete("filetext/" + name);
            }
        });
        return files;
    }

    synchronized List<byte[]> forgetChat(long group) {
        List<byte[]> files = new ArrayList<>();
        store.transaction(() -> {
            for (String dir : new String[]{"text/", "filetext/"}) {
                for (String key : store.keys(dir)) {
                    byte[] value = store.get(key);
                    if (value == null || value.length < 20 || ByteBuffer.wrap(value).getLong() != group) {
                        continue;
                    }
                    if (dir.equals("filetext/") && value.length > 20) {
                        files.add(Arrays.copyOfRange(value, 20, value.length));
                    }
                    store.delete(key);
                }
            }
            for (String dir : new String[]{"newer/", "first/", "editing/"}) {
                for (String key : store.keys(dir + group + "/")) {
                    store.delete(key);
                }
            }
        });
        return files;
    }

    interface TextSink {
        boolean text(String name, long from, int messageId, boolean file, byte[] body);
    }

    void eachText(long group, TextSink sink) {
        for (String dir : new String[]{"text/", "filetext/"}) {
            for (String key : store.keys(dir)) {
                final byte[] value = store.get(key);
                if (value == null || value.length < 20 || ByteBuffer.wrap(value).getLong() != group) {
                    continue;
                }
                final ByteBuffer in = ByteBuffer.wrap(value);
                if (!sink.text(key.substring(dir.length()), in.getLong(8), Math.abs(in.getInt(16)), dir.equals("filetext/"), Arrays.copyOfRange(value, 20, value.length))) {
                    return;
                }
            }
        }
    }

    static String textName(String text) {
        return name(sha(text.getBytes(StandardCharsets.UTF_8)));
    }

    interface FileSink {
        void file(long group, byte[] info);
    }

    void eachFile(FileSink sink) {
        for (String key : store.keys("filetext/")) {
            byte[] value = store.get(key);
            if (value != null && value.length > 20) {
                sink.file(ByteBuffer.wrap(value).getLong(), Arrays.copyOfRange(value, 20, value.length));
            }
        }
    }

    synchronized String secret(String name) {
        byte[] value = store.get("secret/" + name);
        return value == null ? null : new String(value, StandardCharsets.UTF_8);
    }

    synchronized void setSecret(String name, String value) {
        store.put("secret/" + name, value.getBytes(StandardCharsets.UTF_8));
    }

    private String myName() {
        return name(pub(identity.getPublicKey().getPublicKey()));
    }

    private static String name(byte[] key) {
        return hex(Arrays.copyOf(sha(key), 16));
    }

    private static long created(byte[] bundle) {
        return ByteBuffer.wrap(bundle).getInt(104) & 0xffffffffL;
    }

    private static byte[] identityOf(byte[] bundle) {
        return Arrays.copyOfRange(bundle, 8, 40);
    }

    private static byte[] tag(byte[] wrapKey) {
        return Arrays.copyOf(sha(wrapKey), 4);
    }

    private static byte[] pub(ECPublicKey key) {
        return key.getPublicKeyBytes();
    }

    private static ECPublicKey publicKey(byte[] raw) throws Exception {
        return ECPublicKey.fromPublicKeyBytes(raw);
    }

    private byte[] signedPart(String what, long group, byte[] data) {
        return concat(("Cryptogram 2 " + what + "\0").getBytes(StandardCharsets.UTF_8), ByteBuffer.allocate(8).putLong(wire(group)).array(), data);
    }

    private static byte[] accountPart(String what, long user, byte[] data) {
        return concat(("Cryptogram 1 account " + what + "\0").getBytes(StandardCharsets.UTF_8), ByteBuffer.allocate(8).putLong(user).array(), data);
    }

    private long wire(long group) {
        if (group <= 0) {
            return group;
        }
        byte[] pair = ByteBuffer.allocate(16).putLong(Math.min(me, group)).putLong(Math.max(me, group)).array();
        return ByteBuffer.wrap(sha(concat("Cryptogram private chat\0".getBytes(StandardCharsets.UTF_8), pair))).getLong() & Long.MAX_VALUE;
    }

    private byte[] context(long group, byte[] sender, byte[] distribution) {
        return concat(ByteBuffer.allocate(8).putLong(wire(group)).array(), sender, distribution);
    }

    private static byte[] aes(int mode, byte[] key, byte[] nonce, byte[] data, byte[] context) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(context);
        return cipher.doFinal(data);
    }

    private static UUID uuid(byte[] raw) {
        ByteBuffer in = ByteBuffer.wrap(raw);
        return new UUID(in.getLong(), in.getLong());
    }

    private static byte[] bytes(ByteBuffer in, int size) {
        if (size < 0 || size > in.remaining()) {
            throw new IllegalArgumentException("damaged");
        }
        byte[] out = new byte[size];
        in.get(out);
        return out;
    }

    static byte[] sha(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte b : data) {
            out.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }

    private static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] p : parts) size += p.length;
        ByteBuffer out = ByteBuffer.allocate(size);
        for (byte[] p : parts) out.put(p);
        return out.array();
    }
}
