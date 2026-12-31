package dev.horizonvoice.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

class ReliableStreamTest {
    @Test
    fun wireLayoutOfSegmentAndAck() {
        val sent = ArrayList<ByteArray>()
        val s = ReliableStream { sent.add(it) }
        s.write(byteArrayOf(9, 8, 7), 0)
        assertEquals(1, sent.size)
        // 3, u64 offset 0, data
        assertArrayEquals(byteArrayOf(3, 0, 0, 0, 0, 0, 0, 0, 0, 9, 8, 7), sent[0])
        sent.clear()
        // an incoming segment at offset 0 is acknowledged with 4, u64 next
        val got = s.onSegment(0, byteArrayOf(1, 2), 0, 2)
        assertArrayEquals(byteArrayOf(1, 2), got)
        assertArrayEquals(byteArrayOf(4, 0, 0, 0, 0, 0, 0, 0, 2), sent[0])
    }

    @Test
    fun deliversInOrderOverALossyLink() {
        val rnd = Random(11)
        for (loss in doubleArrayOf(0.0, 0.2, 0.5)) {
            val toB = ArrayList<ByteArray>()
            val toA = ArrayList<ByteArray>()
            val a = ReliableStream { toB.add(it) }
            val b = ReliableStream { toA.add(it) }
            val data = ByteArray(40_000).also(rnd::nextBytes)
            var got = ByteArray(0)
            var now = 1000L
            a.write(data.copyOfRange(0, 25_000), now)
            a.write(data.copyOfRange(25_000, 40_000), now)
            var step = 0
            while (step++ < 3000 && !(got.size == data.size && a.unacked() == 0)) {
                now += 50
                val wire = ArrayList(toB); toB.clear(); wire.shuffle(rnd)
                for (pt in wire) {
                    if (rnd.nextDouble() < loss) continue
                    if (pt[0].toInt() == 3) {
                        got += b.onSegment(ByteBuffer.wrap(pt, 1, 8).long, pt, 9, pt.size - 9)
                    }
                }
                val back = ArrayList(toA); toA.clear()
                for (pt in back) {
                    if (rnd.nextDouble() < loss) continue
                    if (pt[0].toInt() == 4) a.onAck(ByteBuffer.wrap(pt, 1, 8).long, now)
                }
                a.tick(now); b.tick(now)
            }
            assertArrayEquals("loss $loss", data, got)
        }
    }

    @Test
    fun aSilentPeerIsGivenUpOn() {
        val s = ReliableStream { }
        s.write(ByteArray(10), 0)
        var alive = true
        var t = 0L
        while (t < 20_000) { alive = s.tick(t); t += 100 }
        assertFalse(alive)
        assertTrue(!s.write(ByteArray(1), t))
    }
}
