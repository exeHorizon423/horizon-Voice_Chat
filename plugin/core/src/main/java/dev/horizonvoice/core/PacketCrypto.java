package dev.horizonvoice.core;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * UDP packet format: 13-byte header (version, session, counter) then ChaCha20-Poly1305 ciphertext
 * with the header as associated data.
 *
 * <p>The nonce is 4 prefix bytes followed by the 8-byte counter. The prefix is the direction:
 * 0 for phone to server, 1 for server to phone. Both directions share one key per session, so the
 * direction prefix keeps the two counters from ever producing the same (key, nonce) pair.
 */
public final class PacketCrypto {
    public static final int VERSION = 1;
    /** First byte of a plaintext login datagram (hello and its answer). */
    public static final int HELLO = 2;
    /** Plaintext kind: the session is over (either direction). */
    public static final int KIND_CLOSE = 5;
    public static final int HEADER_LEN = 13;
    public static final int TAG_LEN = 16;
    public static final int DIR_CLIENT_TO_SERVER = 0;
    public static final int DIR_SERVER_TO_CLIENT = 1;

    private PacketCrypto() {}

    private static byte[] nonce(int direction, long counter) {
        return ByteBuffer.allocate(12).putInt(direction).putLong(counter).array();
    }

    /** Build a full datagram: header + encrypted plaintext. */
    public static byte[] seal(byte[] key, int session, long counter, int direction, byte[] plaintext) {
        try {
            byte[] header = ByteBuffer.allocate(HEADER_LEN)
                    .put((byte) VERSION).putInt(session).putLong(counter).array();
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce(direction, counter)));
            c.updateAAD(header);
            byte[] ct = c.doFinal(plaintext);
            byte[] out = new byte[HEADER_LEN + ct.length];
            System.arraycopy(header, 0, out, 0, HEADER_LEN);
            System.arraycopy(ct, 0, out, HEADER_LEN, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Decrypt a datagram whose header was already parsed. Returns the plaintext, or null when the
     * authentication tag does not match.
     */
    public static byte[] open(byte[] key, byte[] datagram, int offset, int length, int direction) {
        if (length < HEADER_LEN + TAG_LEN) {
            return null;
        }
        try {
            long counter = ByteBuffer.wrap(datagram, offset + 5, 8).getLong();
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce(direction, counter)));
            c.updateAAD(datagram, offset, HEADER_LEN);
            return c.doFinal(datagram, offset + HEADER_LEN, length - HEADER_LEN);
        } catch (AEADBadTagException e) {
            return null;
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }
}
