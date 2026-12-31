package dev.horizonvoice.app;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * ChaCha20-Poly1305 (RFC 8439) in plain Java. Used for the control channel because the platform cipher is missing on Android 8 and 8.1 (API 26, 27), or
 * behaves differently (some Android versions), so the voice relay produces exactly the same bytes
 * as the Rust engine and the JDK.
 */
public final class ChaChaPoly {
    public static final int TAG_LEN = 16;
    private static final BigInteger P = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));
    private static final BigInteger MASK128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);
    private static final BigInteger CLAMP = new BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16);

    private ChaChaPoly() {}

    private static int rotl(int v, int n) {
        return (v << n) | (v >>> (32 - n));
    }

    private static void quarter(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 7);
    }

    /** One 64-byte ChaCha20 block. */
    private static byte[] block(byte[] key, int counter, byte[] nonce) {
        ByteBuffer k = ByteBuffer.wrap(key).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer n = ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN);
        int[] s = new int[16];
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) {
            s[4 + i] = k.getInt(i * 4);
        }
        s[12] = counter;
        for (int i = 0; i < 3; i++) {
            s[13 + i] = n.getInt(i * 4);
        }
        int[] x = s.clone();
        for (int i = 0; i < 10; i++) {
            quarter(x, 0, 4, 8, 12); quarter(x, 1, 5, 9, 13); quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15);
            quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12); quarter(x, 2, 7, 8, 13); quarter(x, 3, 4, 9, 14);
        }
        ByteBuffer out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            out.putInt(x[i] + s[i]);
        }
        return out.array();
    }

    private static byte[] stream(byte[] key, byte[] nonce, byte[] in, int off, int len) {
        byte[] out = new byte[len];
        for (int pos = 0, ctr = 1; pos < len; pos += 64, ctr++) {
            byte[] ks = block(key, ctr, nonce);
            int n = Math.min(64, len - pos);
            for (int i = 0; i < n; i++) {
                out[pos + i] = (byte) (in[off + pos + i] ^ ks[i]);
            }
        }
        return out;
    }

    private static BigInteger le(byte[] b, int off, int len) {
        byte[] be = new byte[len + 1]; // leading zero keeps it positive
        for (int i = 0; i < len; i++) {
            be[len - i] = b[off + i];
        }
        return new BigInteger(be);
    }

    private static byte[] poly1305(byte[] otk, byte[] msg) {
        BigInteger r = le(otk, 0, 16).and(CLAMP);
        BigInteger s = le(otk, 16, 16);
        BigInteger acc = BigInteger.ZERO;
        for (int i = 0; i < msg.length; i += 16) {
            int n = Math.min(16, msg.length - i);
            byte[] blk = new byte[n + 1];
            for (int j = 0; j < n; j++) {
                blk[n - j] = msg[i + j];
            }
            blk[0] = 1; // the "1" bit appended to every block
            acc = acc.add(new BigInteger(1, blk)).multiply(r).mod(P);
        }
        BigInteger t = acc.add(s).and(MASK128);
        byte[] out = new byte[16];
        byte[] be = t.toByteArray();
        for (int i = 0; i < 16 && i < be.length; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    private static byte[] macData(byte[] aad, int aadOff, int aadLen, byte[] ct, int ctOff, int ctLen) {
        int padA = (16 - aadLen % 16) % 16;
        int padC = (16 - ctLen % 16) % 16;
        ByteBuffer b = ByteBuffer.allocate(aadLen + padA + ctLen + padC + 16).order(ByteOrder.LITTLE_ENDIAN);
        b.put(aad, aadOff, aadLen).put(new byte[padA]).put(ct, ctOff, ctLen).put(new byte[padC]);
        b.putLong(aadLen).putLong(ctLen);
        return b.array();
    }

    /** Returns ciphertext followed by the 16-byte tag. */
    public static byte[] seal(byte[] key, byte[] nonce, byte[] aad, byte[] plain) {
        byte[] otk = Arrays.copyOf(block(key, 0, nonce), 32);
        byte[] ct = stream(key, nonce, plain, 0, plain.length);
        byte[] tag = poly1305(otk, macData(aad, 0, aad.length, ct, 0, ct.length));
        byte[] out = Arrays.copyOf(ct, ct.length + TAG_LEN);
        System.arraycopy(tag, 0, out, ct.length, TAG_LEN);
        return out;
    }

    /** Returns the plaintext, or null when the tag does not match. */
    public static byte[] open(byte[] key, byte[] nonce, byte[] aad, int aadOff, int aadLen, byte[] data, int off, int len) {
        if (len < TAG_LEN) {
            return null;
        }
        int ctLen = len - TAG_LEN;
        byte[] otk = Arrays.copyOf(block(key, 0, nonce), 32);
        byte[] tag = poly1305(otk, macData(aad, aadOff, aadLen, data, off, ctLen));
        int diff = 0;
        for (int i = 0; i < TAG_LEN; i++) {
            diff |= tag[i] ^ data[off + ctLen + i];
        }
        if (diff != 0) {
            return null;
        }
        return stream(key, nonce, data, off, ctLen);
    }
}
