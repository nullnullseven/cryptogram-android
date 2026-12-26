package org.cryptogram;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.zip.GZIPInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Files: every file has its own random key and is sealed in pieces of 64 KB (AES-256-GCM). The number of the piece and
 * the mark of the last one are in the nonce, so pieces cannot be swapped, dropped or cut off. No Android classes here.
 */
public final class FileCrypto {

    static final int PIECE = 64 * 1024;
    private static final int TAG = 16;
    private static final byte[] CONTEXT = "cryptogram file 1".getBytes(StandardCharsets.US_ASCII);
    static final long MAX_SIZE = 1900L * 1024 * 1024;

    private FileCrypto() {}

    /** Everything about a file that Telegram must not know. Travels inside the encrypted message. */
    public static final class Info {
        public static final int FILE = 0, PHOTO = 1, VIDEO = 2, GIF = 3, ROUND = 4, VOICE = 5, MUSIC = 6, STICKER = 7;
        public int kind;
        public byte[] key = new byte[32];
        public long size;
        public int width, height, durationMs;
        public boolean spoiler, silent;
        public String mime = "", name = "", performer = "", title = "", emoji = "";
        public byte[] waveform = new byte[0], thumb = new byte[0];
        public String caption = "";

        public byte[] encode() {
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(bytes);
                out.writeByte(1);
                out.writeByte(kind);
                out.write(key);
                out.writeLong(size);
                out.writeShort(width);
                out.writeShort(height);
                out.writeInt(durationMs);
                out.writeByte((spoiler ? 1 : 0) | (silent ? 2 : 0));
                small(out, cut(mime, 60));
                small(out, cutName(name, 100));
                small(out, cut(performer, 60));
                small(out, cut(title, 60));
                small(out, cut(emoji, 40));
                out.writeByte(waveform.length);
                out.write(waveform);
                out.writeByte(thumb.length);
                out.write(thumb);
                byte[] text = caption.getBytes(StandardCharsets.UTF_8);
                out.writeShort(text.length);
                out.write(text);
                return bytes.toByteArray();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Null if it makes no sense: the sender is a member of the group, but not necessarily a friend. */
        public static Info decode(byte[] data) {
            try {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
                Info info = new Info();
                if (in.readByte() != 1) {
                    return null;
                }
                info.kind = in.readByte();
                in.readFully(info.key);
                info.size = in.readLong();
                info.width = in.readUnsignedShort();
                info.height = in.readUnsignedShort();
                info.durationMs = in.readInt();
                int flags = in.readByte();
                info.spoiler = (flags & 1) != 0;
                info.silent = (flags & 2) != 0;
                info.mime = small(in);
                info.name = cleanName(small(in));
                info.performer = small(in);
                info.title = small(in);
                info.emoji = small(in);
                in.readFully(info.waveform = new byte[in.readUnsignedByte()]);
                in.readFully(info.thumb = new byte[in.readUnsignedByte()]);
                byte[] text = new byte[in.readUnsignedShort()];
                in.readFully(text);
                info.caption = new String(text, StandardCharsets.UTF_8);
                boolean picture = info.kind == PHOTO || info.kind == VIDEO || info.kind == GIF || info.kind == ROUND || info.kind == STICKER;
                if (info.kind < FILE || info.kind > STICKER || info.size <= 0 || info.size > MAX_SIZE || info.durationMs < 0
                        || info.width > 20000 || info.height > 20000 || picture && (info.width == 0 || info.height == 0)) {
                    return null;
                }
                return info;
            } catch (IOException e) {
                return null;
            }
        }

        /** Only for the name on the disk. */
        public String extension() {
            switch (kind) {
                case PHOTO: return ".jpg";
                case ROUND: return ".mp4";
                case VOICE: return ".ogg";
            }
            int dot = name.lastIndexOf('.');
            String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.US);
            return ext.matches("[a-z0-9]{1,8}") ? "." + ext : kind == VIDEO || kind == GIF ? ".mp4" : "";
        }

        private static void small(DataOutputStream out, String s) throws IOException {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            out.writeByte(bytes.length);
            out.write(bytes);
        }

        private static String small(DataInputStream in) throws IOException {
            byte[] bytes = new byte[in.readUnsignedByte()];
            in.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** Cuts to a number of bytes without breaking a letter. */
    static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        int bytes = 0, i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes > max) {
                break;
            }
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    static String cutName(String name, int max) {
        name = cleanName(name);
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 && name.length() - dot <= 10 ? name.substring(dot) : "";
        String whole = cut(name, max);
        return whole.equals(name) ? name : cut(name, max - ext.getBytes(StandardCharsets.UTF_8).length) + ext;
    }

    /** No paths, no control characters, and no direction marks that make "exe.jpg" out of "gpj.exe". */
    static String cleanName(String name) {
        if (name == null) {
            return "";
        }
        name = name.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", "_");
        return name.startsWith(".") ? "_" + name.substring(1) : name;
    }

    /** A vector sticker is at most 64 KB when packed, but Telegram keeps it on the phone unpacked, and that is what gets sent. */
    static final int MAX_TGS = 4 * 1024 * 1024;
    private static final int MAX_TGS_DEPTH = 100;

    /** JSON, packed or not, of a sane size and depth: a "bomb" must not reach the native code that draws vector stickers. */
    static boolean isTgs(File file) {
        if (file.length() > MAX_TGS) {
            return false;
        }
        try (InputStream plain = new BufferedInputStream(new FileInputStream(file))) {
            plain.mark(2);
            boolean packed = plain.read() == 0x1f && plain.read() == 0x8b;
            plain.reset();
            InputStream in = packed ? new GZIPInputStream(plain) : plain;
            byte[] buffer = new byte[16 * 1024];
            int total = 0, depth = 0;
            boolean text = false, escaped = false, started = false, ended = false;
            for (int count; (count = in.read(buffer)) >= 0; ) {
                total += count;
                if (total > MAX_TGS) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    byte c = buffer[i];
                    if (text) {
                        if (escaped) {
                            escaped = false;
                        } else if (c == '\\') {
                            escaped = true;
                        } else if (c == '"') {
                            text = false;
                        }
                    } else if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                        continue;
                    } else if (ended || !started && c != '{') {
                        return false;
                    } else if (c == '"') {
                        text = true;
                    } else if (c == '{' || c == '[') {
                        started = true;
                        if (++depth > MAX_TGS_DEPTH) {
                            return false;
                        }
                    } else if (c == '}' || c == ']') {
                        ended = --depth == 0;
                    }
                }
            }
            return ended;
        } catch (IOException e) {
            return false;
        }
    }

    /** The size with padding: otherwise a known sticker or video could be recognized by its exact length. */
    static long padded(long size) {
        if (size <= PIECE) {
            return PIECE;
        }
        // Padmé: at most 12% more, and only a rough size remains visible
        int e = 63 - Long.numberOfLeadingZeros(size);
        int s = 64 - Long.numberOfLeadingZeros(e);
        long mask = (1L << (e - s)) - 1;
        return (size + mask) & ~mask;
    }

    static long sealedSize(long size) {
        long padded = padded(size);
        return padded + (padded + PIECE - 1) / PIECE * TAG;
    }

    private static Cipher cipher(int mode, byte[] key, long piece, boolean last) throws GeneralSecurityException {
        byte[] nonce = ByteBuffer.allocate(12).putLong(piece).putInt(last ? 1 : 0).array();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, nonce));
        cipher.updateAAD(CONTEXT);
        return cipher;
    }

    /** The key must be new for every call. */
    static void seal(File from, File to, byte[] key, long size) throws IOException, GeneralSecurityException {
        long total = padded(size), done = 0;
        byte[] piece = new byte[PIECE];
        try (InputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            for (long n = 0; done < total; n++) {
                int length = (int) Math.min(PIECE, total - done);
                int real = (int) Math.max(0, Math.min(length, size - done));
                full(in, piece, real);
                java.util.Arrays.fill(piece, real, length, (byte) 0);
                done += length;
                out.write(cipher(Cipher.ENCRYPT_MODE, key, n, done == total).doFinal(piece, 0, length));
            }
            if (in.read() >= 0) {
                throw new IOException("the file is being changed");
            }
            out.getFD().sync();
        }
    }

    /** Nothing is written that has not been checked. GeneralSecurityException means damaged or forged. */
    static void open(File from, File to, byte[] key, long size) throws IOException, GeneralSecurityException {
        long total = padded(size), done = 0;
        if (from.length() != sealedSize(size)) {
            throw new GeneralSecurityException("wrong length");
        }
        byte[] piece = new byte[PIECE + TAG];
        try (InputStream in = new BufferedInputStream(new FileInputStream(from)); OutputStream out = new FileOutputStream(to)) {
            for (long n = 0; done < total; n++) {
                int length = (int) Math.min(PIECE, total - done);
                full(in, piece, length + TAG);
                byte[] plain = cipher(Cipher.DECRYPT_MODE, key, n, done + length == total).doFinal(piece, 0, length + TAG);
                out.write(plain, 0, (int) Math.max(0, Math.min(length, size - done)));
                done += length;
            }
        }
    }

    private static void full(InputStream in, byte[] to, int length) throws IOException {
        for (int n = 0; n < length; ) {
            int read = in.read(to, n, length - n);
            if (read < 0) {
                throw new EOFException();
            }
            n += read;
        }
    }

    /** The name on the disk depends on the key only: the same for the sender and for everybody else. */
    static String diskName(Info info) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(info.key);
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                s.append(String.format("%02x", hash[i]));
            }
            return s + info.extension();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
