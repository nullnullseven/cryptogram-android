package org.cryptogram;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The file format of a backup. No Android classes here, so that it can be tested on a computer.
 *
 * With a code:     "CGMB1", 16 random bytes. The key comes from a random code of 30 digits (about 100 bits).
 * With a password: "CGMB2", 32 bytes of salt, 16 random bytes. A password can be guessed, so every guess is made expensive:
 * Argon2id with 64 MB of memory gives a master key (it stays the same until the password is changed), and the master key
 * with the random bytes gives the key of the file.
 *
 * Then pieces of 64 KB sealed with AES-256-GCM. The key is different in every file. The number of the piece and the mark of the last
 * one are in the nonce: pieces cannot be swapped, dropped or cut off. Outside only a rounded size is visible.
 */
final class Backup {

    static final int CODE_LENGTH = 30;
    private static final byte[] MAGIC = "CGMB1".getBytes(StandardCharsets.US_ASCII), MAGIC_PASSWORD = "CGMB2".getBytes(StandardCharsets.US_ASCII);
    private static final int PASSWORD_SALT = 32, ARGON_ROUNDS = 6, ARGON_MEMORY_KB = 64 * 1024, ARGON_LANES = 4;
    private static final int SALT = 16, PIECE = 64 * 1024, TAG = 16, ROUNDS = 100_000;
    private static final int MAX_VALUE = 1 << 20;

    private Backup() {}

    static final class WrongCodeException extends GeneralSecurityException {
        /** the file was made with a password, not with a code */
        final boolean password;
        WrongCodeException(boolean password) { super("wrong code"); this.password = password; }
    }

    /** What a backup is locked with: either a code or a password. The password itself is never kept. */
    static final class Secret {
        final String code;
        final byte[] salt, master;

        private Secret(String code, byte[] salt, byte[] master) {
            this.code = code;
            this.salt = salt;
            this.master = master;
        }

        static Secret ofCode(String code) {
            return new Secret(code, null, null);
        }

        /** Slow on purpose. */
        static Secret ofPassword(String password) {
            byte[] salt = new byte[PASSWORD_SALT];
            new SecureRandom().nextBytes(salt);
            return new Secret(null, salt, stretch(password, salt));
        }

        boolean isPassword() {
            return master != null;
        }

        /** Slow on purpose. */
        boolean matches(String password) {
            return isPassword() && java.security.MessageDigest.isEqual(master, stretch(password, salt));
        }

        String save() {
            return Base62.encode(salt) + ":" + Base62.encode(master);
        }

        static Secret load(String saved) {
            int colon = saved == null ? -1 : saved.indexOf(':');
            if (colon < 0) {
                return null;
            }
            byte[] salt = Base62.decode(saved.substring(0, colon), 0), master = Base62.decode(saved, colon + 1);
            return salt == null || master == null || salt.length != PASSWORD_SALT || master.length != 32 ? null : new Secret(null, salt, master);
        }

        private byte[] newHead() {
            byte[] fresh = new byte[SALT];
            new SecureRandom().nextBytes(fresh);
            return isPassword() ? join(MAGIC_PASSWORD, salt, fresh) : join(MAGIC, fresh);
        }

        private byte[] key(byte[] head) throws GeneralSecurityException {
            byte[] fresh = Arrays.copyOfRange(head, head.length - SALT, head.length);
            if (!isPassword()) {
                return derive(code, fresh, ROUNDS);
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            mac.update("Cryptogram backup 2".getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(fresh);
        }
    }

    /** Everything that may open the files: what the phone remembers and what has been typed. */
    static final class Keyring {
        private final java.util.List<Secret> secrets = new java.util.ArrayList<>();
        private final String password;
        /** what has opened the first file */
        Secret opened;

        Keyring(java.util.Collection<Secret> known, String typedCode, String typedPassword) {
            if (typedCode != null) {
                secrets.add(Secret.ofCode(typedCode));
            }
            secrets.addAll(known);
            password = typedPassword;
        }

        private java.util.List<Secret> fitting(byte[] head) {
            boolean withPassword = head.length > MAGIC.length + SALT;
            byte[] salt = withPassword ? Arrays.copyOfRange(head, MAGIC.length, MAGIC.length + PASSWORD_SALT) : null;
            java.util.List<Secret> result = new java.util.ArrayList<>();
            for (Secret s : secrets) {
                if (withPassword ? s.isPassword() && Arrays.equals(s.salt, salt) : !s.isPassword()) {
                    result.add(s);
                }
            }
            if (withPassword && result.isEmpty() && password != null) {
                Secret s = new Secret(null, salt, stretch(password, salt));
                // files of one password have the same salt: the slow work is done once
                secrets.add(s);
                result.add(s);
            }
            return result;
        }
    }

    private static byte[] join(byte[]... parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    /** The same password must work from any keyboard: letters with marks have several notations in Unicode. */
    static String cleanPassword(String typed) {
        return java.text.Normalizer.normalize(typed, java.text.Normalizer.Form.NFKC).trim().replaceAll("\\s+", " ");
    }

    static byte[] stretch(String password, byte[] salt) {
        org.bouncycastle.crypto.generators.Argon2BytesGenerator argon = new org.bouncycastle.crypto.generators.Argon2BytesGenerator();
        argon.init(new org.bouncycastle.crypto.params.Argon2Parameters.Builder(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_id)
                .withVersion(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(ARGON_ROUNDS).withMemoryAsKB(ARGON_MEMORY_KB).withParallelism(ARGON_LANES).withSalt(salt).build());
        byte[] out = new byte[32];
        argon.generateBytes(cleanPassword(password).getBytes(StandardCharsets.UTF_8), out);
        return out;
    }

    private static final String[] COMMON = {"password", "passw0rd", "пароль", "gfhjkm", "parol", "qwerty", "йцукен", "asdfgh", "фывапр", "zxcvbn", "ячсмит",
            "qazwsx", "1q2w3e", "iloveyou", "welcome", "admin", "telegram", "телеграм", "cryptogram", "криптограм", "123456", "654321", "abcdef", "абвгд"};

    /** Null if good enough; otherwise what to tell the user. People guess words, names, dates and keyboard rows first. */
    static String weakness(String typed) {
        String password = cleanPassword(typed);
        int length = password.codePointCount(0, password.length());
        if (length < 8) {
            return "Нужно не меньше 8 символов.";
        }
        if (length > 200) {
            return "Слишком длинный пароль.";
        }
        String rest = password.toLowerCase(java.util.Locale.ROOT);
        for (String common : COMMON) {
            rest = rest.replace(common, "");
        }
        if (rest.length() < password.length() && rest.trim().length() < 8) {
            return "Такие пароли подбирают первыми: в нём слишком известное сочетание.";
        }
        if (password.toLowerCase(java.util.Locale.ROOT).codePoints().distinct().count() < 5) {
            return "Слишком много одинаковых символов.";
        }
        if (password.matches("[\\d\\p{Punct} ]+")) {
            return length >= 16 ? null : "Одни цифры подобрать легко: добавьте слова.";
        }
        int words = password.split(" ").length;
        if (words >= 3 && length >= 14) {
            return null;
        }
        if (password.matches("[\\p{L} ]+[\\d\\p{Punct} ]*")) {
            return length >= 16 ? null : "Слово или имя с цифрами подобрать легко. Возьмите фразу из 4–5 несвязанных слов.";
        }
        int kinds = (password.matches(".*\\p{Ll}.*") ? 1 : 0) + (password.matches(".*\\p{Lu}.*") ? 1 : 0) + (password.matches(".*\\d.*") ? 1 : 0)
                + (password.matches(".*[^\\p{L}\\d].*") ? 1 : 0);
        return length >= (kinds >= 3 ? 8 : kinds == 2 ? 11 : 16) ? null : "Пароль простоват: сделайте его длиннее или возьмите фразу из 4–5 слов.";
    }

    interface Sink {
        void entry(String key, byte[] value) throws Exception;
    }

    interface Source {
        void writeTo(Sink sink) throws Exception;
    }

    static final class Header {
        long user, time;
        int count;
    }

    static String newCode() {
        SecureRandom random = new SecureRandom();
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append((char) ('0' + random.nextInt(10)));
        }
        return code.toString();
    }

    /** Only the digits; null if their number is wrong. */
    static String cleanCode(String typed) {
        StringBuilder code = new StringBuilder();
        for (int i = 0; typed != null && i < typed.length(); i++) {
            int digit = Character.digit(typed.charAt(i), 10);
            if (digit >= 0) {
                code.append((char) ('0' + digit));
            }
        }
        return code.length() == CODE_LENGTH ? code.toString() : null;
    }

    /** One block of PBKDF2-HMAC-SHA256; Android has it ready only since version 8. */
    static byte[] derive(String code, byte[] salt, int rounds) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(code.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        mac.update(salt);
        byte[] u = mac.doFinal(new byte[]{0, 0, 0, 1});
        byte[] out = u.clone();
        for (int i = 1; i < rounds; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) {
                out[j] ^= u[j];
            }
        }
        return out;
    }

    private static Cipher cipher(int mode, byte[] key, byte[] head, long piece, boolean last) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, ByteBuffer.allocate(12).putLong(piece).putInt(last ? 1 : 0).array()));
        cipher.updateAAD(head);
        return cipher;
    }

    // ---- writing ----

    private static final class Sealer extends OutputStream {
        private final OutputStream out;
        private final byte[] key, head, piece = new byte[PIECE];
        private int filled;
        private long number;
        long total;

        Sealer(OutputStream out, byte[] key, byte[] head) {
            this.out = out;
            this.key = key;
            this.head = head;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] data, int from, int length) throws IOException {
            total += length;
            while (length > 0) {
                if (filled == PIECE) {
                    flushPiece(false);
                }
                int n = Math.min(length, PIECE - filled);
                System.arraycopy(data, from, piece, filled, n);
                filled += n;
                from += n;
                length -= n;
            }
        }

        private void flushPiece(boolean last) throws IOException {
            try {
                out.write(cipher(Cipher.ENCRYPT_MODE, key, head, number++, last).doFinal(piece, 0, filled));
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            filled = 0;
        }

        void finish() throws IOException {
            byte[] zeros = new byte[PIECE];
            for (long left = FileCrypto.padded(total) - total; left > 0; ) {
                int n = (int) Math.min(left, PIECE);
                write(zeros, 0, n);
                left -= n;
            }
            flushPiece(true);
            out.flush();
        }
    }

    /** Returns the number of entries. Does not close the stream. */
    static int write(OutputStream to, Secret secret, long user, long time, Source source) throws Exception {
        byte[] head = secret.newHead();
        to.write(head);
        Sealer sealer = new Sealer(to, secret.key(head), head);
        DataOutputStream out = new DataOutputStream(sealer);
        out.writeLong(user);
        out.writeLong(time);
        int[] count = new int[1];
        source.writeTo((key, value) -> {
            if (value.length > MAX_VALUE) {
                throw new IOException("too big: " + key);
            }
            out.writeByte(1);
            out.writeUTF(key);
            out.writeInt(value.length);
            out.write(value);
            count[0]++;
        });
        out.writeByte(0);
        out.writeInt(count[0]);
        out.flush();
        sealer.finish();
        return count[0];
    }

    // ---- reading ----

    private static final class Opener extends InputStream {
        private final InputStream in;
        private final Keyring keyring;
        private final byte[] head;
        private byte[] key;
        private byte[] next = new byte[PIECE + TAG];
        private int nextLength;
        private ByteArrayInputStream plain = new ByteArrayInputStream(new byte[0]);
        private long number;
        private boolean finished;
        GeneralSecurityException damaged;

        Opener(InputStream in, Keyring keyring, byte[] head) throws IOException {
            this.in = in;
            this.keyring = keyring;
            this.head = head;
            nextLength = fill(next);
        }

        private int fill(byte[] to) throws IOException {
            int n = 0;
            while (n < to.length) {
                int read = in.read(to, n, to.length - n);
                if (read < 0) {
                    break;
                }
                n += read;
            }
            return n;
        }

        /** Finds out which of the secrets fits. */
        private byte[] first(byte[] piece, int length) throws GeneralSecurityException {
            for (Secret secret : keyring.fitting(head)) {
                byte[] candidate = secret.key(head);
                try {
                    byte[] result = cipher(Cipher.DECRYPT_MODE, candidate, head, 0, finished).doFinal(piece, 0, length);
                    key = candidate;
                    if (keyring.opened == null) {
                        keyring.opened = secret;
                    }
                    return result;
                } catch (GeneralSecurityException ignore) {
                    // the next one
                }
            }
            throw new WrongCodeException(head.length > MAGIC.length + SALT);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] to, int from, int length) throws IOException {
            while (plain.available() == 0) {
                if (finished) {
                    return -1;
                }
                byte[] current = next;
                int currentLength = nextLength;
                next = new byte[PIECE + TAG];
                nextLength = currentLength < current.length ? 0 : fill(next);
                finished = nextLength == 0;
                try {
                    plain = new ByteArrayInputStream(number == 0 ? first(current, currentLength)
                            : cipher(Cipher.DECRYPT_MODE, key, head, number, finished).doFinal(current, 0, currentLength));
                } catch (GeneralSecurityException e) {
                    damaged = e instanceof WrongCodeException ? e : new GeneralSecurityException("damaged");
                    throw new IOException(e);
                }
                number++;
            }
            return plain.read(to, from, length);
        }
    }

    /**
     * Reads to the very end. Every entry handed to the sink is authentic, but whether the file is whole is known only
     * after the return: call once with an empty sink before changing anything.
     */
    static Header read(InputStream from, Keyring keyring, Sink sink) throws Exception {
        byte[] magic = new byte[MAGIC.length], rest;
        try {
            DataInputStream data = new DataInputStream(from);
            data.readFully(magic);
            boolean withPassword = Arrays.equals(magic, MAGIC_PASSWORD);
            if (!withPassword && !Arrays.equals(magic, MAGIC)) {
                throw new IOException("not a backup");
            }
            data.readFully(rest = new byte[withPassword ? PASSWORD_SALT + SALT : SALT]);
        } catch (EOFException e) {
            throw new IOException("not a backup");
        }
        byte[] head = join(magic, rest);
        Opener opener = new Opener(from, keyring, head);
        DataInputStream in = new DataInputStream(opener);
        try {
            Header header = new Header();
            header.user = in.readLong();
            header.time = in.readLong();
            while (in.readByte() == 1) {
                String key = in.readUTF();
                int length = in.readInt();
                if (length < 0 || length > MAX_VALUE) {
                    throw new IOException("bad length");
                }
                byte[] value = new byte[length];
                in.readFully(value);
                sink.entry(key, value);
                header.count++;
            }
            if (in.readInt() != header.count) {
                throw new IOException("bad count");
            }
            byte[] padding = new byte[8192];
            while (in.read(padding) >= 0) {
                // the padding is checked too, otherwise a cut file would pass
            }
            return header;
        } catch (IOException e) {
            throw opener.damaged != null ? opener.damaged : e;
        }
    }
}
