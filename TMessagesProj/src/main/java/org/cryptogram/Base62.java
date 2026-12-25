package org.cryptogram;

import java.math.BigInteger;
import java.util.Arrays;

/**
 * Bytes as letters and digits only. Base64 would need two more characters ("+/" or "-_"), and Telegram
 * treats a doubled underscore as formatting. 32 bytes become 43 characters, the same density as Base64.
 */
public final class Base62 {

    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final BigInteger BASE = BigInteger.valueOf(62);
    private static final int BLOCK = 32;
    private static final int[] CHARS = new int[BLOCK + 1];

    static {
        for (int bytes = 1; bytes <= BLOCK; bytes++) {
            BigInteger max = BigInteger.ONE.shiftLeft(bytes * 8);
            int chars = 0;
            for (BigInteger p = BigInteger.ONE; p.compareTo(max) < 0; p = p.multiply(BASE)) {
                chars++;
            }
            CHARS[bytes] = chars;
        }
    }

    private Base62() {}

    public static String encode(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 43 / 32 + 2);
        for (int from = 0; from < data.length; from += BLOCK) {
            int bytes = Math.min(BLOCK, data.length - from);
            BigInteger n = new BigInteger(1, Arrays.copyOfRange(data, from, from + bytes));
            char[] block = new char[CHARS[bytes]];
            for (int i = block.length - 1; i >= 0; i--) {
                BigInteger[] qr = n.divideAndRemainder(BASE);
                block[i] = ALPHABET.charAt(qr[1].intValue());
                n = qr[0];
            }
            out.append(block);
        }
        return out.toString();
    }

    /** Null if the text is not something encode() could have produced. */
    public static byte[] decode(String text, int from) {
        int chars = text.length() - from;
        int full = chars / CHARS[BLOCK];
        int rest = chars % CHARS[BLOCK];
        int restBytes = 0;
        if (rest > 0) {
            while (restBytes < BLOCK && CHARS[restBytes] != rest) {
                restBytes++;
            }
            if (CHARS[restBytes] != rest) {
                return null;
            }
        }
        byte[] out = new byte[full * BLOCK + restBytes];
        for (int o = 0; o < out.length; o += BLOCK) {
            int bytes = Math.min(BLOCK, out.length - o);
            BigInteger n = BigInteger.ZERO;
            for (int i = 0; i < CHARS[bytes]; i++) {
                int digit = ALPHABET.indexOf(text.charAt(from++));
                if (digit < 0) {
                    return null;
                }
                n = n.multiply(BASE).add(BigInteger.valueOf(digit));
            }
            if (n.bitLength() > bytes * 8) {
                return null;
            }
            byte[] raw = n.toByteArray();
            int skip = Math.max(0, raw.length - bytes);
            System.arraycopy(raw, skip, out, o + bytes - (raw.length - skip), raw.length - skip);
        }
        return out;
    }
}
