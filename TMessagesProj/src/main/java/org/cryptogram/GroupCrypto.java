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
    static final int MAX_FILE_BYTES = 621;
    private static final byte TEXT = 1, FILE = 2;
    static final int RECIPIENTS_PER_HANDOUT = 29;
    static final int BUNDLES_PER_DIRECTORY = 20;
    static final long ROTATE_SENDER_KEY_SEC = 7 * 86400;
    static final long ROTATE_WRAP_KEY_SEC = 30 * 86400;
    static final int ROTATE_AFTER_MESSAGES = 400;

    private static final int BUNDLE = 8 + 32 + 32 + 4 + 64;
    private static final int WRAPPED = 4 + 81;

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
        SERVICE,
        TEXT,
        NO_KEY,
        REJECTED
    }

    public static final class Result {
        public final Kind kind;
        public final String text;
        public final byte[] file;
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
    }

    public static final class Outgoing {
        public final String text;
        private final List<byte[]> recipients;
        private final UUID distribution;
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
    }

    public static boolean isOurs(String text) {
        if (text == null || text.length() < PREFIX.length() + 40 || !text.startsWith(PREFIX)) {
            return false;
        }
        return "HKDMS".indexOf(text.charAt(PREFIX.length())) >= 0 && text.indexOf(' ') < 0;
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
        byte[] mine = store.get(old + "/wrap"), other = store.get(now + "/other");
        if (from >= 0 || to >= 0 || from == to || mine == null || isJoined(to)
                || other != null && ByteBuffer.wrap(other).getLong() > created(Arrays.copyOfRange(mine, 32, mine.length))) {
            return false;
        }
        store.transaction(() -> {
            for (String slot : new String[]{"/wrap", "/wrapold"}) {
                byte[] wrap = store.get(old + slot);
                if (wrap != null) {
                    byte[] unsigned = Arrays.copyOfRange(wrap, 32, 32 + BUNDLE - 64);
                    store.put(now + slot, concat(Arrays.copyOf(wrap, 32), unsigned, identity.getPrivateKey().calculateSignature(signedPart("hello", to, unsigned))));
                }
            }
            store.put(now + "/greet", new byte[]{1});
            store.put(now + "/from", ByteBuffer.allocate(8).putLong(from).array());
            for (String dir : new String[]{"/seen/", "/pending/", "/notice/"}) {
                for (String path : store.keys(old + dir)) {
                    String target = now + path.substring(old.length());
                    byte[] value = store.get(path);
                    if (value != null && store.get(target) == null) {
                        store.put(target, value);
                    }
                }
            }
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
        boolean direct = ByteBuffer.wrap(known).getLong() == 0;
        if (direct) {
            ByteBuffer.wrap(known).putLong(MOVED);
        }
        if (there == null) {
            store.put(target, known);
            return;
        }
        byte[] bundle = Arrays.copyOfRange(known, 8, known.length), newer = Arrays.copyOfRange(there, 8, there.length);
        boolean thereDirect = ByteBuffer.wrap(there).getLong() == 0;
        if (Arrays.equals(identityOf(bundle), identityOf(newer))) {
            if (created(bundle) > created(newer)) {
                store.put(target, known);
            } else if (!thereDirect && direct) {
                ByteBuffer.wrap(there).putLong(MOVED);
                store.put(target, there);
            }
        } else if (thereDirect && (!direct || created(newer) > created(bundle))) {
            store.put("g/" + to + "/notice/" + user, identityOf(newer));
            store.put("g/" + to + "/newcomer", new byte[]{1});
        } else {
            store.put(target, known);
            String seen = "/seen/" + user + "/" + name(identityOf(newer));
            if (store.get(path.substring(0, path.indexOf("/dev/")) + seen) == null) {
                store.delete("g/" + to + seen);
            }
        }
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

    public synchronized String join(long group, long now) {
        byte[][] result = new byte[1][];
        store.transaction(() -> {
            byte[] old = store.get("g/" + group + "/wrap");
            if (old != null) {
                store.put("g/" + group + "/wrapold", old);
            }
            byte[] moved = store.get("g/" + group + "/from");
            if (moved != null) {
                boolean left = false;
                for (String slot : new String[]{"/wrap", "/wrapold"}) {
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
            byte[] unsigned = ByteBuffer.allocate(BUNDLE - 64).putLong(me).put(pub(identity.getPublicKey().getPublicKey()))
                    .put(pub(key.publicKey())).putInt((int) after(group, now)).array();
            byte[] bundle = concat(unsigned, identity.getPrivateKey().calculateSignature(signedPart("hello", group, unsigned)));
            store.put("g/" + group + "/wrap", concat(key.serialize(), bundle));
            result[0] = bundle;
        });
        return PREFIX + "H" + Base62.encode(result[0]);
    }

    private long after(long group, long now) {
        long at = now;
        for (String slot : new String[]{"/wrap", "/wrapold"}) {
            byte[] mine = store.get("g/" + group + slot);
            if (mine != null) {
                at = Math.max(at, created(Arrays.copyOfRange(mine, 32, mine.length)) + 1);
            }
        }
        byte[] other = store.get("g/" + group + "/other");
        if (other != null) {
            at = Math.max(at, ByteBuffer.wrap(other).getLong() + 1);
        }
        return Math.min(at, now + 86400);
    }

    public synchronized boolean replaced(long group) {
        return !isJoined(group) && store.get("g/" + group + "/wrapold") != null;
    }

    public synchronized void leave(long group) {
        store.delete("g/" + group + "/wrap");
    }

    public synchronized Result receive(long group, long from, int messageId, boolean forwarded, String text, long now) {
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
                return receiveText(group, from, messageId, forwarded, text);
            }
            if (forwarded) {
                return result[0];
            }
            byte[] data = Base62.decode(text, PREFIX.length() + 1);
            if (data == null) {
                return result[0];
            }
            store.transaction(() -> {
                if (type == 'H') {
                    result[0] = new Result(data.length == BUNDLE ? acceptBundle(group, from, data, 0, now) : Kind.REJECTED, null);
                } else if (type == 'D') {
                    receiveDirectory(group, from, data, now);
                    result[0] = new Result(Kind.SERVICE, null);
                } else {
                    result[0] = new Result(receiveHandout(group, from, data, now), null);
                }
            });
        } catch (Exception e) {
            return new Result(Kind.REJECTED, null);
        }
        return result[0];
    }

    private Kind acceptBundle(long group, long from, byte[] bundle, long relayedBy, long now) {
        long created = created(bundle);
        if (from <= 0 || ByteBuffer.wrap(bundle).getLong() != from || created > now + 86400) {
            return Kind.REJECTED;
        }
        byte[] key = identityOf(bundle);
        try {
            byte[] unsigned = Arrays.copyOf(bundle, BUNDLE - 64);
            if (!publicKey(key).verifySignature(signedPart("hello", group, unsigned), Arrays.copyOfRange(bundle, BUNDLE - 64, BUNDLE))) {
                return Kind.REJECTED;
            }
        } catch (Exception e) {
            return Kind.REJECTED;
        }
        if (from == me) {
            byte[] mine = store.get("g/" + group + "/wrap");
            boolean otherDevice = !Arrays.equals(key, pub(identity.getPublicKey().getPublicKey()));
            if (relayedBy == 0 && otherDevice) {
                byte[] other = store.get("g/" + group + "/other");
                if (other == null || created > ByteBuffer.wrap(other).getLong()) {
                    store.put("g/" + group + "/other", ByteBuffer.allocate(8).putLong(created).array());
                }
            }
            if (relayedBy == 0 && otherDevice && mine != null && created > created(Arrays.copyOfRange(mine, 32, mine.length))) {
                store.put("g/" + group + "/wrapold", mine);
                store.delete("g/" + group + "/wrap");
                return Kind.HELLO_CHANGED;
            }
            return Kind.SERVICE;
        }
        String path = "g/" + group + "/dev/" + from;
        byte[] known = store.get(path);
        byte[] record = concat(ByteBuffer.allocate(8).putLong(relayedBy).array(), bundle);
        byte[] verified = store.get("verified/" + from);
        boolean blocked = verified != null && !Arrays.equals(verified, key);
        if (known == null) {
            if (blocked) {
                if (relayedBy == 0) {
                    store.put("g/" + group + "/pending/" + from, record);
                    return Kind.HELLO_BLOCKED;
                }
                return Kind.REJECTED;
            }
            saveDevice(group, from, record);
            if (relayedBy == 0) {
                store.put("g/" + group + "/newcomer", new byte[]{1});
            }
            return Kind.HELLO;
        }
        byte[] knownBundle = Arrays.copyOfRange(known, 8, known.length);
        boolean knownRelayed = ByteBuffer.wrap(known).getLong() != 0, knownMoved = ByteBuffer.wrap(known).getLong() == MOVED;
        if (Arrays.equals(identityOf(knownBundle), key)) {
            if (created > created(knownBundle) || relayedBy == 0 && knownRelayed && created == created(knownBundle)) {
                if (knownMoved && relayedBy != 0) {
                    ByteBuffer.wrap(record).putLong(MOVED);
                }
                saveDevice(group, from, record);
                if (knownMoved && !Arrays.equals(Arrays.copyOfRange(knownBundle, 40, 72), Arrays.copyOfRange(bundle, 40, 72))) {
                    forgetHanded(group, key);
                    if (relayedBy == 0) {
                        store.put("g/" + group + "/newcomer", new byte[]{1});
                    }
                }
            }
            return Kind.SERVICE;
        }
        if (relayedBy != 0) {
            return Kind.SERVICE;
        }
        if ((!knownRelayed || knownMoved) && created <= created(knownBundle)) {
            return Kind.SERVICE;
        }
        if (blocked) {
            store.put("g/" + group + "/pending/" + from, record);
            return Kind.HELLO_BLOCKED;
        }
        saveDevice(group, from, record);
        store.put("g/" + group + "/newcomer", new byte[]{1});
        store.put("g/" + group + "/notice/" + from, key);
        return Kind.HELLO_CHANGED;
    }

    private void saveDevice(long group, long user, byte[] record) {
        store.put("g/" + group + "/dev/" + user, record);
        store.put("g/" + group + "/seen/" + user + "/" + name(identityOf(Arrays.copyOfRange(record, 8, record.length))), new byte[]{1});
        store.delete("g/" + group + "/pending/" + user);
    }

    private void receiveDirectory(long group, long from, byte[] data, long now) {
        if (group > 0 || from <= 0 || data.length % BUNDLE != 0) {
            return;
        }
        for (int i = 0; i < data.length; i += BUNDLE) {
            byte[] bundle = Arrays.copyOfRange(data, i, i + BUNDLE);
            long user = ByteBuffer.wrap(bundle).getLong();
            if (user != me) {
                acceptBundle(group, user, bundle, from == me ? 0x7fffffffffffffffL : from, now);
            }
        }
        store.delete("g/" + group + "/newcomer");
    }

    private Kind receiveHandout(long group, long from, byte[] data, long now) {
        Kind[] hello = new Kind[1];
        Kind result = openHandout(group, from, data, now, hello);
        return hello[0] == Kind.HELLO || hello[0] == Kind.HELLO_CHANGED ? hello[0] : result;
    }

    private Kind openHandout(long group, long from, byte[] data, long now, Kind[] hello) {
        int head = BUNDLE + 16 + 12 + 2;
        if (from == me) {
            return Kind.SERVICE;
        }
        if (data.length < head + 2 + 64) {
            return Kind.REJECTED;
        }
        byte[] bundle = Arrays.copyOf(data, BUNDLE);
        byte[] key = identityOf(bundle);
        byte[] body = Arrays.copyOf(data, data.length - 64);
        try {
            if (ByteBuffer.wrap(bundle).getLong() != from
                    || !publicKey(key).verifySignature(signedPart("handout", group, body), Arrays.copyOfRange(data, data.length - 64, data.length))) {
                return Kind.REJECTED;
            }
            Kind kind = hello[0] = acceptBundle(group, from, bundle, 0, now);
            if (store.get("g/" + group + "/seen/" + from + "/" + name(key)) == null || kind == Kind.REJECTED || kind == Kind.HELLO_BLOCKED) {
                return kind == Kind.HELLO_BLOCKED ? kind : Kind.REJECTED;
            }
            byte[] verified = store.get("verified/" + from);
            if (verified != null && !Arrays.equals(verified, key)) {
                return Kind.REJECTED;
            }
            ByteBuffer in = ByteBuffer.wrap(body);
            in.position(BUNDLE);
            byte[] distribution = bytes(in, 16);
            byte[] nonce = bytes(in, 12);
            byte[] sealed = bytes(in, in.getShort());
            byte[] context = context(group, key, distribution);
            byte[] content = null;
            for (String slot : new String[]{"/wrap", "/wrapold"}) {
                byte[] mine = store.get("g/" + group + slot);
                if (mine == null || content != null) {
                    continue;
                }
                ECPrivateKey wrap = new ECPrivateKey(Arrays.copyOf(mine, 32));
                byte[] tag = tag(pub(wrap.publicKey()));
                ByteBuffer list = in.duplicate();
                while (content == null && list.remaining() >= WRAPPED) {
                    byte[] t = bytes(list, 4);
                    byte[] wrapped = bytes(list, WRAPPED - 4);
                    if (Arrays.equals(t, tag)) {
                        try {
                            content = wrap.open(wrapped, "Cryptogram handout", context);
                        } catch (Exception ignore) {
                        }
                    }
                }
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
                if (known == null) {
                    new GroupSessionBuilder(senderKeys).process(new SignalProtocolAddress(name(key), 1), message);
                    store.put(path, owner);
                }
            }
            return Kind.SERVICE;
        } catch (Exception e) {
            return Kind.REJECTED;
        }
    }

    private Result receiveText(long group, long from, int messageId, boolean forwarded, String text) throws Exception {
        String path = "text/" + name(sha(text.getBytes(StandardCharsets.UTF_8)));
        byte[] saved = store.get(path);
        byte savedType = TEXT;
        if (saved == null) {
            saved = store.get("file" + path);
            savedType = FILE;
        }
        if (saved != null) {
            ByteBuffer in = ByteBuffer.wrap(saved);
            long savedGroup = in.getLong(), savedFrom = in.getLong();
            int savedId = in.getInt();
            if (!forwarded && (savedGroup != group || savedFrom != from
                    || from != me && savedId != 0 && messageId > 0 && savedId != messageId)) {
                return new Result(Kind.REJECTED, null);
            }
            return Result.opened(savedType, Arrays.copyOfRange(saved, 20, saved.length));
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
        byte[] verified = store.get("verified/" + from);
        if (ByteBuffer.wrap(owner).getLong() != from || verified != null && !Arrays.equals(verified, Arrays.copyOfRange(owner, 8, 40))) {
            return new Result(Kind.REJECTED, null);
        }
        Result[] result = {new Result(Kind.REJECTED, null)};
        Runnable open = () -> {
            byte type;
            byte[] body;
            try {
                byte[] plain = new GroupCipher(senderKeys, new SignalProtocolAddress(name(Arrays.copyOfRange(owner, 8, 40)), 1)).decrypt(data);
                ByteBuffer in = ByteBuffer.wrap(plain);
                type = in.get();
                if (type != TEXT && type != FILE || in.getLong() != wire(group) || in.getLong() != from) {
                    return;
                }
                body = bytes(in, in.getShort());
            } catch (NoSessionException e) {
                result[0] = new Result(Kind.NO_KEY, null);
                return;
            } catch (DuplicateMessageException e) {
                return;
            } catch (Exception e) {
                return;
            }
            store.put((type == FILE ? "file" : "") + path, concat(ByteBuffer.allocate(20).putLong(group).putLong(from).putInt(messageId).array(), body));
            result[0] = Result.opened(type, body);
        };
        try {
            store.transaction(open);
        } catch (RuntimeException e) {
            return new Result(Kind.NO_KEY, null);
        }
        return result[0];
    }

    public synchronized List<Outgoing> prepare(long group, Collection<Long> participants, long now) throws NobodyException {
        return prepare(group, participants, now, 0);
    }

    static long maxAge(long autoDelete) {
        return autoDelete <= 0 ? ROTATE_SENDER_KEY_SEC : Math.max(3600, Math.min(ROTATE_SENDER_KEY_SEC, autoDelete / 4));
    }

    public synchronized List<Outgoing> prepare(long group, Collection<Long> participants, long now, long autoDelete) throws NobodyException {
        Set<Long> inGroup = new LinkedHashSet<>(participants);
        Map<String, byte[]> readers = new HashMap<>();
        List<byte[]> direct = new ArrayList<>();
        for (String path : store.keys("g/" + group + "/dev/")) {
            byte[] record = store.get(path);
            long user = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
            if (record == null || !usable(group, user, record, inGroup)) {
                continue;
            }
            byte[] bundle = Arrays.copyOfRange(record, 8, record.length);
            readers.put(name(identityOf(bundle)), bundle);
            if (ByteBuffer.wrap(record).getLong() == 0) {
                direct.add(bundle);
            }
        }
        if (readers.isEmpty()) {
            startWaiting(group, inGroup, now);
            return new ArrayList<>();
        }
        List<Outgoing> out = new ArrayList<>();
        byte[] mine = store.get("g/" + group + "/wrap");
        if (mine == null) {
            throw new IllegalStateException("not joined");
        }
        if (now - created(Arrays.copyOfRange(mine, 32, mine.length)) > ROTATE_WRAP_KEY_SEC) {
            out.add(new Outgoing(join(group, now), null, null));
            mine = store.get("g/" + group + "/wrap");
        }
        byte[] myBundle = Arrays.copyOfRange(mine, 32, mine.length);

        if (store.get("g/" + group + "/newcomer") != null) {
            if (direct.size() > 1) {
                for (int i = 0; i < direct.size(); i += BUNDLES_PER_DIRECTORY) {
                    byte[] data = concat(direct.subList(i, Math.min(direct.size(), i + BUNDLES_PER_DIRECTORY)).toArray(new byte[0][]));
                    out.add(new Outgoing(PREFIX + "D" + Base62.encode(data), null, null));
                }
            } else {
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
            if (early == null && (lost || age > maxAge(autoDelete) || age < -86400 || in.getInt() >= ROTATE_AFTER_MESSAGES) || !readers.keySet().containsAll(have)) {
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
            if (expired != null) {
                store.delete("sk/" + myName() + "/" + uuid(Arrays.copyOf(expired, 16)));
            }
        }
        List<byte[]> missing = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : readers.entrySet()) {
            if (!have.contains(e.getKey())) {
                missing.add(e.getValue());
            }
        }
        if (missing.isEmpty()) {
            return out;
        }
        try {
            byte[] distribution = Arrays.copyOf(state, 16);
            byte[] key = pub(identity.getPublicKey().getPublicKey());
            byte[] context = context(group, key, distribution);
            byte[] message = early != null ? early : new GroupSessionBuilder(senderKeys).create(new SignalProtocolAddress(myName(), 1), uuid(distribution)).serialize();
            for (int i = 0; i < missing.size(); i += RECIPIENTS_PER_HANDOUT) {
                List<byte[]> part = missing.subList(i, Math.min(missing.size(), i + RECIPIENTS_PER_HANDOUT));
                byte[] content = new byte[32], nonce = new byte[12];
                random.nextBytes(content);
                random.nextBytes(nonce);
                byte[] sealed = aes(Cipher.ENCRYPT_MODE, content, nonce, message, context);
                ByteBuffer body = ByteBuffer.allocate(BUNDLE + 16 + 12 + 2 + sealed.length + part.size() * WRAPPED);
                body.put(myBundle).put(distribution).put(nonce).putShort((short) sealed.length).put(sealed);
                List<byte[]> names = new ArrayList<>();
                for (byte[] bundle : part) {
                    byte[] wrap = Arrays.copyOfRange(bundle, 40, 72);
                    body.put(tag(wrap)).put(publicKey(wrap).seal(content, "Cryptogram handout", context));
                    names.add(Arrays.copyOf(sha(identityOf(bundle)), 16));
                }
                byte[] signature = identity.getPrivateKey().calculateSignature(signedPart("handout", group, body.array()));
                out.add(new Outgoing(PREFIX + "K" + Base62.encode(concat(body.array(), signature)), names, uuid(distribution)));
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    public synchronized void delivered(long group, Outgoing message) {
        if (message.recipients == null) {
            if (message.text.charAt(PREFIX.length()) == 'D') {
                store.delete("g/" + group + "/newcomer");
            }
            return;
        }
        byte[] state = store.get("g/" + group + "/out");
        if (state != null && uuid(Arrays.copyOf(state, 16)).equals(message.distribution)) {
            store.transaction(() -> {
                store.put("g/" + group + "/out", concat(state, concat(message.recipients.toArray(new byte[0][]))));
                store.delete("g/" + group + "/early");
                store.delete("g/" + group + "/greet");
            });
        }
    }

    private void startWaiting(long group, Set<Long> inGroup, long now) throws NobodyException {
        if (group <= 0 || group == me || !inGroup.contains(group)
                || !store.keys("g/" + group + "/dev/").isEmpty() || !store.keys("g/" + group + "/pending/").isEmpty()) {
            throw new NobodyException();
        }
        if (!isJoined(group)) {
            throw new IllegalStateException("not joined");
        }
        byte[] state = store.get("g/" + group + "/out");
        if (early(group, state) != null) {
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
            return isJoined(group) && store.get("g/" + group + "/greet") != null && store.keys("g/" + group + "/notice/").isEmpty();
        }
        if (!isJoined(group) || !isWaiting(group)) {
            return false;
        }
        byte[] record = store.get("g/" + group + "/dev/" + group);
        return record != null && store.get("g/" + group + "/notice/" + group) == null && usable(group, group, record, java.util.Collections.singleton(group));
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
        for (String key : store.keys("g/-")) {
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
        return seal(group, TEXT, body);
    }

    public String encryptFile(long group, byte[] info) {
        if (info.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("too long");
        }
        String result = seal(group, FILE, info);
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

    private synchronized String seal(long group, byte type, byte[] body) {
        if (group == me) {
            return sealSafe(type, body);
        }
        String[] result = new String[1];
        store.transaction(() -> {
            byte[] state = store.get("g/" + group + "/out");
            if (state == null || state.length <= 28 && early(group, state) == null) {
                throw new IllegalStateException("nobody has our key");
            }
            ByteBuffer plain = ByteBuffer.allocate((19 + body.length + 31) / 32 * 32);
            plain.put(type).putLong(wire(group)).putLong(me).putShort((short) body.length).put(body);
            try {
                byte[] sealed = new GroupCipher(senderKeys, new SignalProtocolAddress(myName(), 1)).encrypt(uuid(Arrays.copyOf(state, 16)), plain.array()).serialize();
                result[0] = PREFIX + "M" + Base62.encode(sealed);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            ByteBuffer.wrap(state).putInt(24, ByteBuffer.wrap(state).getInt(24) + 1);
            store.put("g/" + group + "/out", state);
            store.put((type == FILE ? "filetext/" : "text/") + name(sha(result[0].getBytes(StandardCharsets.UTF_8))),
                    concat(ByteBuffer.allocate(20).putLong(group).putLong(me).putInt(0).array(), body));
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

    private boolean usable(long group, long user, byte[] record, Set<Long> inGroup) {
        if (record == null) {
            return false;
        }
        long relayedBy = ByteBuffer.wrap(record).getLong();
        return inGroup.contains(user) && (relayedBy == 0 || relayedBy == MOVED || inGroup.contains(relayedBy)) && store.get("g/" + group + "/pending/" + user) == null;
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
        for (long user : users) {
            byte[] record = store.get("g/" + group + "/dev/" + user);
            boolean blocked = store.get("g/" + group + "/pending/" + user) != null;
            if (!blocked && !usable(group, user, record, inGroup) || !inGroup.contains(user)) {
                continue;
            }
            Member m = new Member();
            m.userId = user;
            m.blocked = blocked;
            m.relayedBy = record == null || ByteBuffer.wrap(record).getLong() == MOVED ? 0 : ByteBuffer.wrap(record).getLong();
            m.verified = !blocked && record != null && Arrays.equals(store.get("verified/" + user), identityOf(Arrays.copyOfRange(record, 8, record.length)));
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
                    ByteBuffer.allocate(8).putLong(me).array(), identity.getPublicKey(),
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
            + "|g/-?[0-9]+/(dev/[0-9]+|seen/[0-9]+/[0-9a-f]{32}|dist/[0-9a-f-]{36})");

    static boolean isText(String key) {
        return key.startsWith("text/") || key.startsWith("filetext/");
    }

    private boolean portable(String key) {
        return PORTABLE.matcher(key).matches() && !key.startsWith("sk/" + myName() + "/");
    }

    void exportTo(Backup.Sink sink) throws Exception {
        List<String> damaged = new ArrayList<>();
        for (String prefix : new String[]{"safe/", "sk/", "g/", "verified/", "text/", "filetext/"}) {
            for (String key : store.keys(prefix)) {
                if (portable(key)) {
                    byte[] value = store.get(key);
                    if (value != null) {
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
                if (!portable(key) || store.get(key) != null) {
                    continue;
                }
                if (isText(key)) {
                    if (value.length < 20) {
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
                } else if (key.contains("/dev/")) {
                    byte[] verified = store.get("verified/" + key.substring(key.lastIndexOf('/') + 1));
                    if (value.length != 8 + BUNDLE || verified != null && !Arrays.equals(verified, identityOf(Arrays.copyOfRange(value, 8, value.length)))) {
                        continue;
                    }
                }
                store.put(key, value);
            }
        });
        return added[0];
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

    static boolean isNews(String key) {
        return isText(key) || isSafeKey(key) || key.startsWith("g/") && key.contains("/dist/");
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

    synchronized List<byte[]> forget(Collection<String> messages) {
        List<byte[]> files = new ArrayList<>();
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
                String path = "text/" + name(sha(text.getBytes(StandardCharsets.UTF_8)));
                byte[] file = store.get("file" + path);
                if (file != null && file.length > 20) {
                    files.add(Arrays.copyOfRange(file, 20, file.length));
                }
                store.delete(path);
                store.delete("file" + path);
            }
        });
        return files;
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
        return ByteBuffer.wrap(bundle).getInt(72) & 0xffffffffL;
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
        return concat(("Cryptogram 1 " + what + "\0").getBytes(StandardCharsets.UTF_8), ByteBuffer.allocate(8).putLong(wire(group)).array(), data);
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
