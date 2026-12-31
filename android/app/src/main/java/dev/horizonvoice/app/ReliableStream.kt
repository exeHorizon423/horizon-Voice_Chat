package dev.horizonvoice.app

import java.nio.ByteBuffer

/**
 * The reliable byte stream of docs/PROTOCOL.md, on top of unreliable UDP datagrams. Pure Kotlin
 * (no Android types) so it runs in plain JVM tests. Same rules as the Java server's copy:
 * segment = `3, u64 offset, data` (at most [SEGMENT] bytes), ack = `4, u64 next`. Go-back-N with a
 * fixed [RTO_MS]; every segment is answered by an ack. Time is passed in.
 */
class ReliableStream(private val out: (ByteArray) -> Unit) {
    private var buf = ByteArray(0)
    private var base = 0L
    private var nextSend = 0L
    private var lastTx = 0L
    private var lastProgress = 0L
    private var dead = false

    private var rcvNext = 0L
    private val pending = java.util.TreeMap<Long, ByteArray>()

    @Synchronized
    fun write(data: ByteArray, now: Long): Boolean {
        if (dead || buf.size + data.size > MAX_PENDING) { dead = true; return false }
        if (base == nextSend && buf.isEmpty()) lastProgress = now
        buf += data
        pump(now)
        return true
    }

    private fun pump(now: Long) {
        while (nextSend - base < WINDOW && nextSend - base < buf.size) {
            val from = (nextSend - base).toInt()
            val len = minOf(SEGMENT, buf.size - from)
            val p = ByteBuffer.allocate(9 + len).put(KIND_SEGMENT.toByte()).putLong(nextSend).put(buf, from, len).array()
            if (nextSend == base) lastTx = now
            nextSend += len
            out(p)
        }
    }

    @Synchronized
    fun onAck(next: Long, now: Long) {
        if (next <= base || next > base + buf.size) return
        buf = buf.copyOfRange((next - base).toInt(), buf.size)
        base = next
        if (nextSend < base) nextSend = base
        lastProgress = now
        lastTx = now
        pump(now)
    }

    /** Call every ~100 ms. False when the peer stopped answering for good. */
    @Synchronized
    fun tick(now: Long): Boolean {
        if (dead) return false
        if (buf.isNotEmpty()) {
            if (now - lastProgress > DEAD_MS) { dead = true; return false }
            if (now - lastTx >= RTO_MS) {
                nextSend = base
                lastTx = now
                pump(now)
            }
        }
        return true
    }

    @Synchronized
    fun unacked(): Int = buf.size

    /** A segment arrived: returns the bytes that became deliverable in order and sends an ack. */
    @Synchronized
    fun onSegment(offset: Long, d: ByteArray, off: Int, len: Int): ByteArray {
        var result = ByteArray(0)
        if (len > 0 && offset >= 0 && offset < rcvNext + RECV_WINDOW && offset + len > rcvNext) {
            if (offset <= rcvNext) {
                val skip = (rcvNext - offset).toInt()
                result = d.copyOfRange(off + skip, off + len)
                rcvNext += result.size
                while (pending.isNotEmpty()) {
                    val e = pending.firstEntry()
                    if (e.key > rcvNext) break
                    pending.pollFirstEntry()
                    if (e.key + e.value.size > rcvNext) {
                        val add = e.value.copyOfRange((rcvNext - e.key).toInt(), e.value.size)
                        result += add
                        rcvNext += add.size
                    }
                }
            } else if (pending.size < 128) {
                val old = pending[offset]
                if (old == null || old.size < len) pending[offset] = d.copyOfRange(off, off + len)
            }
        }
        out(ByteBuffer.allocate(9).put(KIND_ACK.toByte()).putLong(rcvNext).array())
        return result
    }

    companion object {
        const val SEGMENT = 1000
        const val WINDOW = 32 * SEGMENT
        const val RECV_WINDOW = 64 * SEGMENT
        const val RTO_MS = 300L
        const val DEAD_MS = 15_000L
        const val MAX_PENDING = 256 * 1024
        const val KIND_SEGMENT = 3
        const val KIND_ACK = 4
        const val KIND_CLOSE = 5
    }
}
