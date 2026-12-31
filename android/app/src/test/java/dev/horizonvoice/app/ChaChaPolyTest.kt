package dev.horizonvoice.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The app's own ChaCha20-Poly1305 must produce exactly what the JDK (and so the Java server) does. */
class ChaChaPolyTest {
    private fun jdk(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        c.init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    @Test
    fun sealMatchesTheJdkAndOpensBothWays() {
        val rnd = Random(5)
        for (len in intArrayOf(0, 1, 15, 16, 17, 63, 64, 65, 200, 1000)) {
            val key = ByteArray(32).also(rnd::nextBytes)
            val nonce = ByteArray(12).also(rnd::nextBytes)
            val aad = ByteArray(13).also(rnd::nextBytes)
            val pt = ByteArray(len).also(rnd::nextBytes)
            val mine = ChaChaPoly.seal(key, nonce, aad, pt)
            assertArrayEquals("seal len=$len", jdk(Cipher.ENCRYPT_MODE, key, nonce, aad, pt), mine)
            assertArrayEquals("open len=$len", pt, ChaChaPoly.open(key, nonce, aad, 0, aad.size, mine, 0, mine.size))
            assertArrayEquals("jdk opens ours len=$len", pt, jdk(Cipher.DECRYPT_MODE, key, nonce, aad, mine))
        }
    }

    @Test
    fun tamperedOrWrongKeyIsRejected() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12)
        val aad = ByteArray(13)
        val sealed = ChaChaPoly.seal(key, nonce, aad, "hello".toByteArray())
        assertNotNull(ChaChaPoly.open(key, nonce, aad, 0, aad.size, sealed, 0, sealed.size))
        val bad = sealed.copyOf().also { it[2] = (it[2].toInt() xor 1).toByte() }
        assertNull(ChaChaPoly.open(key, nonce, aad, 0, aad.size, bad, 0, bad.size))
        assertNull(ChaChaPoly.open(ByteArray(32), nonce, aad, 0, aad.size, sealed, 0, sealed.size))
        assertNull(ChaChaPoly.open(key, nonce, ByteArray(13) { 1 }, 0, aad.size, sealed, 0, sealed.size))
    }

    @Test
    fun wireSealAndOpenRoundTripWithTheControlChannelBit() {
        val key = ByteArray(32) { (it * 3).toByte() }
        val d = Wire.seal(key, 0x1234, 7L or Long.MIN_VALUE, Wire.DIR_CLIENT_TO_SERVER, byteArrayOf(4, 1, 2, 3))
        // header layout: version, session, counter (bit 63 = control)
        val bb = ByteBuffer.wrap(d)
        org.junit.Assert.assertEquals(1, bb.get().toInt())
        org.junit.Assert.assertEquals(0x1234, bb.int)
        org.junit.Assert.assertEquals(7L or Long.MIN_VALUE, bb.long)
        val (ctr, pt) = Wire.open(key, 0x1234, d, d.size, Wire.DIR_CLIENT_TO_SERVER)!!
        org.junit.Assert.assertEquals(7L or Long.MIN_VALUE, ctr)
        assertArrayEquals(byteArrayOf(4, 1, 2, 3), pt)
        assertNull(Wire.open(key, 0x1234, d, d.size, Wire.DIR_SERVER_TO_CLIENT)) // direction is part of the nonce
        assertNull(Wire.open(key, 0x9999, d, d.size, Wire.DIR_CLIENT_TO_SERVER))
    }
}
