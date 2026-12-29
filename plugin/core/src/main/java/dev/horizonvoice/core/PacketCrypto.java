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
    public static final int HEADER_LEN = 13;
    public static final int TAG_LEN = 16;
    public static final int DIR_CLIENT_TO_SERVER = 0;
    public static final int DIR_SERVER_TO_CLIENT = 1;

    private PacketCrypto() {}

    /**
     * True when the platform's ChaCha20-Poly1305 gives exactly the bytes of the plain-Java
     * implementation. If not (an Android version with another cipher name or behaviour), the
     * plain-Java implementation is used for every packet.
     */
    private static final boolean PLATFORM = platformWorks();

    private static boolean platformWorks() {
        try {
            byte[] key = new byte[32];
            for (int i = 0; i < key.length; i++) {
                key[i] = (byte) (i * 7 + 1);
            }
            byte[] aad = {1, 2, 3, 4, 5};
            byte[] plain = "horizon voice self test, longer than one block of sixty-four bytes......".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] nonce = nonce(1, 42);
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            c.updateAAD(aad);
            byte[] platform = c.doFinal(plain);
            return java.util.Arrays.equals(platform, ChaChaPoly.seal(key, nonce, aad, plain));
        } catch (Throwable e) {
            return false;
        }
    }

    private static byte[] nonce(int direction, long counter) {
        return ByteBuffer.allocate(12).putInt(direction).putLong(counter).array();
    }

    /** Build a full datagram: header + encrypted plaintext. */
    public static byte[] seal(byte[] key, int session, long counter, int direction, byte[] plaintext) {
        try {
            byte[] header = ByteBuffer.allocate(HEADER_LEN)
                    .put((byte) VERSION).putInt(session).putLong(counter).array();
            byte[] ct;
            if (PLATFORM) {
                Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce(direction, counter)));
                c.updateAAD(header);
                ct = c.doFinal(plaintext);
            } else {
                ct = ChaChaPoly.seal(key, nonce(direction, counter), header, plaintext);
            }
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
            if (!PLATFORM) {
                return ChaChaPoly.open(key, nonce(direction, counter), datagram, offset, HEADER_LEN,
                        datagram, offset + HEADER_LEN, length - HEADER_LEN);
            }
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
