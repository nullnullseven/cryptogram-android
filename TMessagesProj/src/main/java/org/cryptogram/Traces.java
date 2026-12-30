package org.cryptogram;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class Traces {

    static final int NOTHING = 0, CLEANED = 1;

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final Set<String> PNG_KEPT = set("tRNS gAMA cHRM sRGB iCCP cICP mDCv cLLi bKGD hIST pHYs sBIT sPLT acTL fcTL fdAT");
    private static final Set<String> WEBP_KEPT = set("VP8_ VP8L VP8X ALPH ANIM ANMF ICCP");
    private static final Set<String> BOXES = set("ftyp styp moov mdat moof mfra sidx ssix free skip wide meta pdin prft emsg");
    private static final Set<String> INSIDE = set("moov trak mdia minf moof traf");
    private static final Set<String> ERASED = set("udta meta uuid XMP_");
    private static final Set<String> SEEN = set("vide soun pict auxv clcp tmcd hint"), WRITTEN = set("text sbtl subt");
    private static final String[] PLACES = {"gps", "latitude", "longitude", "home("};
    private static final byte[] NO_EXIF = {0, 0, 0, 6, 'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0};
    private static final int MAX_META = 16 * 1024 * 1024, MAX_DEPTH = 8;

    private Traces() {}

    private static Set<String> set(String names) {
        return new HashSet<>(Arrays.asList(names.split(" ")));
    }

    static int clean(File from, File to) throws IOException {
        final byte[] head = new byte[16];
        final int length;
        try (InputStream in = new FileInputStream(from)) {
            length = read(in, head);
        }
        if (length >= 3 && (head[0] & 255) == 0xff && (head[1] & 255) == 0xd8 && (head[2] & 255) == 0xff) {
            return copy(from, to, Traces::jpeg);
        }
        if (length >= 8 && Arrays.equals(Arrays.copyOf(head, 8), PNG)) {
            return copy(from, to, Traces::png);
        }
        if (length >= 12 && name(head, 0).equals("RIFF") && name(head, 8).equals("WEBP")) {
            return webp(from, to);
        }
        if (length >= 8 && (head[0] == 'I' && head[1] == 'I' && head[2] == 42 && head[3] == 0 || head[0] == 'M' && head[1] == 'M' && head[2] == 0 && head[3] == 42)) {
            if (tiff(from)) {
                throw new IOException("raw picture");
            }
            return NOTHING;
        }
        final String box = length >= 12 ? name(head, 4) : "";
        if (box.equals("ftyp") && name(head, 8).equals("crx_")) {
            throw new IOException("raw picture");
        }
        if (box.equals("ftyp") ? !name(head, 8).startsWith("M4A") && !name(head, 8).startsWith("M4B") : box.equals("moov") || box.equals("mdat") || box.equals("wide")) {
            return boxes(from, to);
        }
        return NOTHING;
    }

    private interface Copier {
        boolean copy(InputStream in, OutputStream out) throws IOException;
    }

    private static int copy(File from, File to, Copier copier) throws IOException {
        final boolean changed;
        try (InputStream in = new BufferedInputStream(new FileInputStream(from), 65536); OutputStream out = new BufferedOutputStream(new FileOutputStream(to), 65536)) {
            changed = copier.copy(in, out);
        }
        return changed ? CLEANED : NOTHING;
    }

    private static int read(InputStream in, byte[] to) throws IOException {
        int done = 0;
        while (done < to.length) {
            final int n = in.read(to, done, to.length - done);
            if (n < 0) {
                break;
            }
            done += n;
        }
        return done;
    }

    private static byte[] exactly(InputStream in, int length) throws IOException {
        final byte[] data = new byte[length];
        if (read(in, data) != length) {
            throw new EOFException();
        }
        return data;
    }

    private static int one(InputStream in) throws IOException {
        final int b = in.read();
        if (b < 0) {
            throw new EOFException();
        }
        return b;
    }

    private static String name(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.ISO_8859_1).replace(' ', '_');
    }

    private static boolean starts(byte[] data, String text) {
        final byte[] start = text.getBytes(StandardCharsets.ISO_8859_1);
        return data.length >= start.length && Arrays.equals(Arrays.copyOf(data, start.length), start);
    }

    private static boolean jpeg(InputStream in, OutputStream out) throws IOException {
        boolean changed = false, turned = false;
        out.write(exactly(in, 2));
        int marker = -1;
        while (true) {
            if (marker < 0) {
                if (one(in) != 0xff) {
                    throw new IOException("marker");
                }
                do {
                    marker = one(in);
                } while (marker == 0xff);
            }
            final int now = marker;
            marker = -1;
            if (now == 0xd9) {
                out.write(0xff);
                out.write(now);
                return in.read() >= 0 || changed;
            }
            if (now == 0 || now == 0xd8) {
                throw new IOException("marker");
            }
            if (now == 1 || now >= 0xd0 && now <= 0xd7) {
                out.write(0xff);
                out.write(now);
                continue;
            }
            final int length = one(in) << 8 | one(in);
            if (length < 2) {
                throw new IOException("length");
            }
            final byte[] data = exactly(in, length - 2);
            final boolean own = now == 0xe0 && starts(data, "JFIF\0") || now == 0xe2 && starts(data, "ICC_PROFILE\0") || now == 0xee && starts(data, "Adobe");
            if ((now >= 0xe0 && now <= 0xef || now == 0xfe) && !own) {
                final int turn = now == 0xe1 && starts(data, "Exif\0\0") && !turned ? turn(data, 6) : 1;
                final byte[] left = turn > 1 && turn <= 8 ? turned(turn) : null;
                if (left != null) {
                    turned = true;
                    segment(out, now, left);
                }
                changed |= left == null || !Arrays.equals(left, data);
                continue;
            }
            segment(out, now, data);
            if (now != 0xda) {
                continue;
            }
            while (marker < 0) {
                int b = in.read();
                if (b < 0) {
                    return changed;
                }
                if (b != 0xff) {
                    out.write(b);
                    continue;
                }
                do {
                    b = in.read();
                } while (b == 0xff);
                if (b < 0) {
                    return changed;
                }
                if (b == 0 || b >= 0xd0 && b <= 0xd7) {
                    out.write(0xff);
                    out.write(b);
                } else {
                    marker = b;
                }
            }
        }
    }

    private static void segment(OutputStream out, int marker, byte[] data) throws IOException {
        out.write(new byte[]{(byte) 0xff, (byte) marker, (byte) (data.length + 2 >> 8), (byte) (data.length + 2)});
        out.write(data);
    }

    private static byte[] turned(int turn) {
        return new byte[]{'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) turn, 0, 0, 0, 0, 0, 0};
    }

    private static int turn(byte[] data, int at) {
        try {
            final ByteBuffer in = ByteBuffer.wrap(data, at, data.length - at).slice();
            in.order(in.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            final int list = in.getInt(4), count = in.getShort(list) & 0xffff;
            for (int i = 0; i < count; i++) {
                if ((in.getShort(list + 2 + i * 12) & 0xffff) == 0x112) {
                    return in.getShort(list + 10 + i * 12) & 0xffff;
                }
            }
        } catch (IndexOutOfBoundsException ignore) {
        }
        return 1;
    }

    private static boolean tiff(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            final byte[] head = new byte[8];
            in.readFully(head);
            final ByteOrder order = head[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
            in.seek(ByteBuffer.wrap(head).order(order).getInt(4) & 0xffffffffL);
            final byte[] count = new byte[2];
            in.readFully(count);
            final byte[] list = new byte[(ByteBuffer.wrap(count).order(order).getShort() & 0xffff) * 12];
            in.readFully(list);
            for (int i = 0; i < list.length; i += 12) {
                final int tag = ByteBuffer.wrap(list).order(order).getShort(i) & 0xffff;
                if (tag == 0x8825 || tag == 0x10f || tag == 0x110 || tag == 0x8769 || tag == 0x2bc) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean png(InputStream in, OutputStream out) throws IOException {
        boolean changed = false;
        out.write(exactly(in, 8));
        while (true) {
            final byte[] head = exactly(in, 8);
            final int length = ByteBuffer.wrap(head).getInt();
            if (length < 0) {
                throw new IOException("length");
            }
            final String name = name(head, 4);
            final boolean kept = Character.isUpperCase(name.charAt(0)) || PNG_KEPT.contains(name);
            if (kept) {
                out.write(head);
            }
            changed |= !kept;
            pass(in, kept ? out : null, length + 4L);
            if (name.equals("IEND")) {
                return in.read() >= 0 || changed;
            }
        }
    }

    private static void pass(InputStream in, OutputStream out, long length) throws IOException {
        final byte[] piece = new byte[65536];
        while (length > 0) {
            final int n = in.read(piece, 0, (int) Math.min(piece.length, length));
            if (n < 0) {
                throw new EOFException();
            }
            if (out != null) {
                out.write(piece, 0, n);
            }
            length -= n;
        }
    }

    private static int webp(File from, File to) throws IOException {
        boolean changed = false;
        try (InputStream in = new BufferedInputStream(new FileInputStream(from), 65536); RandomAccessFile out = new RandomAccessFile(to, "rw")) {
            out.setLength(0);
            final byte[] top = exactly(in, 12);
            out.write(top);
            long rest = (ByteBuffer.wrap(top).order(ByteOrder.LITTLE_ENDIAN).getInt(4) & 0xffffffffL) - 4;
            changed = from.length() > rest + 12;
            final byte[] head = new byte[8];
            while (rest >= 8) {
                if (read(in, head) < 8) {
                    break;
                }
                final long length = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt(4) & 0xffffffffL, padded = length + (length & 1);
                final String name = name(head, 0);
                rest -= 8 + padded;
                if (!WEBP_KEPT.contains(name)) {
                    changed = true;
                    pass(in, null, length);
                    if ((length & 1) == 1) {
                        in.read();
                    }
                    continue;
                }
                out.write(head);
                if (name.equals("VP8X") && length >= 1 && length < 1024) {
                    final byte[] data = exactly(in, (int) padded);
                    changed |= (data[0] & 0x0c) != 0;
                    data[0] &= ~0x0c;
                    out.write(data);
                    continue;
                }
                final byte[] piece = new byte[65536];
                for (long left = padded; left > 0; ) {
                    final int n = in.read(piece, 0, (int) Math.min(piece.length, left));
                    if (n < 0) {
                        if (left == 1 && (length & 1) == 1) {
                            out.write(0);
                            break;
                        }
                        throw new EOFException();
                    }
                    out.write(piece, 0, n);
                    left -= n;
                }
            }
            final long size = out.length() - 8;
            out.seek(4);
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) size).array());
        }
        return changed ? CLEANED : NOTHING;
    }

    private static int boxes(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            pass(in, out, from.length());
        }
        try (RandomAccessFile file = new RandomAccessFile(to, "rw")) {
            return boxes(file, 0, file.length(), 0) ? CLEANED : NOTHING;
        }
    }

    private static boolean boxes(RandomAccessFile file, long at, long end, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("depth");
        }
        boolean changed = false;
        while (end - at >= 8) {
            file.seek(at);
            final byte[] head = new byte[8];
            file.readFully(head);
            final String name = name(head, 4);
            long size = ByteBuffer.wrap(head).getInt() & 0xffffffffL;
            int start = 8;
            if (size == 1) {
                size = file.readLong();
                start = 16;
            } else if (size == 0) {
                size = end - at;
            }
            if (size < start || size > end - at) {
                if (depth == 0 && at > 0) {
                    erase(file, at, end);
                    return true;
                }
                if (depth > 0 && allZero(file, at, end)) {
                    return changed;
                }
                throw new IOException("box");
            }
            if (depth == 0 && name.equals("meta") && isPicture(file, at + start, at + size)) {
                changed |= items(file, at + start, at + size);
            } else if (depth == 0 ? name.equals("meta") || !BOXES.contains(name) : ERASED.contains(name)) {
                file.seek(at + 4);
                file.write("free".getBytes(StandardCharsets.US_ASCII));
                erase(file, at + start, at + size);
                changed = true;
            } else if (depth == 0 && (name.equals("free") || name.equals("skip") || name.equals("wide")) || depth > 0 && (name.equals("free") || name.equals("skip"))) {
                if (!allZero(file, at + start, at + size)) {
                    erase(file, at + start, at + size);
                    changed = true;
                }
            } else if (name.equals("mvhd") || name.equals("tkhd") || name.equals("mdhd")) {
                changed |= dates(file, at + start, at + size);
            } else if (name.equals("trak") && notes(file, at + start, at + size)) {
                file.seek(at + 4);
                file.write("free".getBytes(StandardCharsets.US_ASCII));
                erase(file, at + start, at + size);
                changed = true;
            } else if (INSIDE.contains(name)) {
                changed |= boxes(file, at + start, at + size, depth + 1);
            }
            at += size;
        }
        if (at < end && depth == 0) {
            erase(file, at, end);
            changed = true;
        }
        return changed;
    }

    private static boolean dates(RandomAccessFile file, long at, long end) throws IOException {
        file.seek(at);
        final long from = at + 4, to = from + (file.read() == 1 ? 16 : 8);
        if (to > end) {
            throw new IOException("dates");
        }
        if (allZero(file, from, to)) {
            return false;
        }
        erase(file, from, to);
        return true;
    }

    private static boolean notes(RandomAccessFile file, long at, long end) throws IOException {
        final long[] media = find(file, at, end, "mdia");
        final long[] handler = media == null ? null : find(file, media[0], media[1], "hdlr");
        if (handler == null || handler[1] - handler[0] < 12) {
            return false;
        }
        final byte[] kind = new byte[4];
        file.seek(handler[0] + 8);
        file.readFully(kind);
        final boolean written = WRITTEN.contains(name(kind, 0));
        if (SEEN.contains(name(kind, 0))) {
            return false;
        }
        final long[] inner = find(file, media[0], media[1], "minf");
        final long[] table = inner == null ? null : find(file, inner[0], inner[1], "stbl");
        if (table == null) {
            throw new IOException("table");
        }
        final long[] wide = find(file, table[0], table[1], "co64");
        final ByteBuffer places = load(file, wide != null ? wide : find(file, table[0], table[1], "stco"));
        final ByteBuffer groups = load(file, find(file, table[0], table[1], "stsc")), sizes = load(file, find(file, table[0], table[1], "stsz"));
        if (written && !samples(file, places, groups, sizes, wide != null, true)) {
            return false;
        }
        samples(file, places, groups, sizes, wide != null, false);
        return true;
    }

    private static boolean samples(RandomAccessFile file, ByteBuffer places, ByteBuffer groups, ByteBuffer sizes, boolean wide, boolean look) throws IOException {
        try {
            final int same = sizes.getInt(4), samples = sizes.getInt(8), chunks = places.getInt(4), rows = groups.getInt(4);
            int sample = 0, row = 0;
            for (int i = 0; i < chunks && sample < samples; i++) {
                while (row + 1 < rows && groups.getInt(8 + (row + 1) * 12) <= i + 1) {
                    row++;
                }
                long length = 0;
                for (int left = groups.getInt(12 + row * 12); left > 0 && sample < samples; left--, sample++) {
                    length += (same != 0 ? same : sizes.getInt(12 + sample * 4)) & 0xffffffffL;
                }
                final long start = wide ? places.getLong(8 + i * 8) : places.getInt(8 + i * 4) & 0xffffffffL;
                if (start < 0 || length > file.length() - start) {
                    throw new IOException("place");
                }
                if (!look) {
                    erase(file, start, start + length);
                } else if (tellsPlace(file, start, length)) {
                    return true;
                }
            }
            if (sample < samples) {
                throw new IOException("samples");
            }
        } catch (IndexOutOfBoundsException e) {
            throw new IOException(e);
        }
        return false;
    }

    private static boolean tellsPlace(RandomAccessFile file, long start, long length) throws IOException {
        if (length > MAX_META) {
            throw new IOException("text");
        }
        final byte[] data = new byte[(int) length];
        file.seek(start);
        file.readFully(data);
        final String text = new String(data, StandardCharsets.ISO_8859_1).replace("\0", "").toLowerCase(Locale.US);
        for (String word : PLACES) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean blank(RandomAccessFile file, long at, long end, boolean exif) throws IOException {
        if (exif && end - at >= NO_EXIF.length) {
            final byte[] now = new byte[NO_EXIF.length];
            file.seek(at);
            file.readFully(now);
            if (Arrays.equals(now, NO_EXIF) && allZero(file, at + now.length, end)) {
                return false;
            }
            erase(file, at, end);
            file.seek(at);
            file.write(NO_EXIF);
            return true;
        }
        if (allZero(file, at, end)) {
            return false;
        }
        erase(file, at, end);
        return true;
    }

    private static boolean allZero(RandomAccessFile file, long at, long end) throws IOException {
        final byte[] piece = new byte[65536];
        file.seek(at);
        while (at < end) {
            final int n = file.read(piece, 0, (int) Math.min(piece.length, end - at));
            if (n < 0) {
                return true;
            }
            for (int i = 0; i < n; i++) {
                if (piece[i] != 0) {
                    return false;
                }
            }
            at += n;
        }
        return true;
    }

    private static void erase(RandomAccessFile file, long at, long end) throws IOException {
        final byte[] zeros = new byte[65536];
        file.seek(at);
        while (at < end) {
            final int n = (int) Math.min(zeros.length, end - at);
            file.write(zeros, 0, n);
            at += n;
        }
    }

    private static boolean isPicture(RandomAccessFile file, long at, long end) throws IOException {
        final long[] handler = find(file, at + 4, end, "hdlr");
        if (handler == null || handler[1] - handler[0] < 12) {
            return false;
        }
        final byte[] data = new byte[12];
        file.seek(handler[0]);
        file.readFully(data);
        return name(data, 8).equals("pict");
    }

    private static long[] find(RandomAccessFile file, long at, long end, String wanted) throws IOException {
        while (end - at >= 8) {
            final byte[] head = new byte[8];
            file.seek(at);
            file.readFully(head);
            long size = ByteBuffer.wrap(head).getInt() & 0xffffffffL;
            int start = 8;
            if (size == 1) {
                size = file.readLong();
                start = 16;
            } else if (size == 0) {
                size = end - at;
            }
            if (size < start || size > end - at) {
                throw new IOException("box");
            }
            if (name(head, 4).equals(wanted)) {
                return new long[]{at + start, at + size};
            }
            at += size;
        }
        return null;
    }

    private static ByteBuffer load(RandomAccessFile file, long[] range) throws IOException {
        if (range == null || range[1] - range[0] > MAX_META) {
            throw new IOException("list");
        }
        final byte[] data = new byte[(int) (range[1] - range[0])];
        file.seek(range[0]);
        file.readFully(data);
        return ByteBuffer.wrap(data);
    }

    private static long number(ByteBuffer in, int size) throws IOException {
        switch (size) {
            case 0:
                return 0;
            case 2:
                return in.getShort() & 0xffff;
            case 4:
                return in.getInt() & 0xffffffffL;
            case 8:
                return in.getLong();
        }
        throw new IOException("size");
    }

    private static boolean items(RandomAccessFile file, long at, long end) throws IOException {
        try {
            final Set<Long> own = new HashSet<>(), exif = new HashSet<>();
            final ByteBuffer names = load(file, find(file, at + 4, end, "iinf"));
            final int version = names.getInt() >>> 24;
            final long count = number(names, version == 0 ? 2 : 4);
            for (long i = 0; i < count; i++) {
                final int begin = names.position(), size = names.getInt(), type = names.getInt(), kind = names.getInt() >>> 24;
                if (size < 12 || type != 0x696e6665) {
                    throw new IOException("item");
                }
                if (kind >= 2) {
                    final long id = number(names, kind == 2 ? 2 : 4);
                    names.getShort();
                    final int what = names.getInt();
                    if (what == 0x45786966 || what == 0x6d696d65 || what == 0x75726920) {
                        own.add(id);
                        if (what == 0x45786966) {
                            exif.add(id);
                        }
                    }
                }
                names.position(begin + size);
            }
            if (own.isEmpty()) {
                return false;
            }
            final long[] inner = find(file, at + 4, end, "idat");
            final ByteBuffer places = load(file, find(file, at + 4, end, "iloc"));
            final int kind = places.getInt() >>> 24, sizes = places.getShort() & 0xffff;
            final int offsetSize = sizes >> 12, lengthSize = sizes >> 8 & 15, baseSize = sizes >> 4 & 15, indexSize = kind == 0 ? 0 : sizes & 15;
            final long all = number(places, kind < 2 ? 2 : 4);
            boolean changed = false;
            for (long i = 0; i < all; i++) {
                final long id = number(places, kind < 2 ? 2 : 4);
                final int method = kind == 0 ? 0 : places.getShort() & 15;
                final int other = places.getShort();
                final long base = number(places, baseSize);
                final int parts = places.getShort() & 0xffff;
                final boolean ours = own.remove(id);
                for (int k = 0; k < parts; k++) {
                    number(places, indexSize);
                    final long offset = number(places, offsetSize), length = number(places, lengthSize);
                    if (!ours) {
                        continue;
                    }
                    final long start = method == 0 ? base + offset : method == 1 && inner != null ? inner[0] + base + offset : -1;
                    final long limit = method == 1 && inner != null ? inner[1] : file.length();
                    if (other != 0 || start < 0 || length <= 0 || start + length > limit || start + length < start) {
                        throw new IOException("place");
                    }
                    changed |= blank(file, start, start + length, exif.contains(id));
                }
            }
            if (!own.isEmpty()) {
                throw new IOException("lost item");
            }
            return changed;
        } catch (IllegalArgumentException | java.nio.BufferUnderflowException e) {
            throw new IOException(e);
        }
    }
}
