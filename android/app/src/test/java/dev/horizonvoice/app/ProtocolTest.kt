package dev.horizonvoice.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer

class ProtocolTest {
    @Test
    fun encodeThenDecodeRoundTrips() {
        val frame = Protocol.encode(Protocol.hello("Alice", "pixel", "abc123"))
        assertEquals(frame.size - 4, ByteBuffer.wrap(frame).int)
        val out = Protocol.FrameReader().feed(frame)
        assertEquals(1, out.size)
        assertEquals("hello", out[0].getString("t"))
        assertEquals("Alice", out[0].getString("name"))
        assertEquals(2, out[0].getInt("proto"))
        assertEquals("abc123", out[0].getString("nonce"))
    }

    @Test
    fun partialAndBackToBackFramesAreHandled() {
        val a = Protocol.encode(Protocol.msg("ping", "n" to 1))
        val b = Protocol.encode(Protocol.msg("ping", "n" to 2))
        val all = a + b
        val r = Protocol.FrameReader()
        val got = ArrayList<JSONObject>()
        for (byte in all) got += r.feed(byteArrayOf(byte)) // one byte at a time
        assertEquals(listOf(1, 2), got.map { it.getInt("n") })
        assertEquals(2, Protocol.FrameReader().feed(all).size) // both at once
    }

    @Test
    fun oversizedAndZeroLengthFramesAreRejected() {
        val big = ByteBuffer.allocate(4).putInt(Protocol.MAX_FRAME + 1).array()
        try { Protocol.FrameReader().feed(big); fail("oversized frame accepted") } catch (_: Protocol.ProtocolException) {}
        try { Protocol.FrameReader().feed(ByteArray(4)); fail("zero length accepted") } catch (_: Protocol.ProtocolException) {}
        try { Protocol.encode(JSONObject().put("x", "a".repeat(Protocol.MAX_FRAME))); fail("encode too large") } catch (_: Protocol.ProtocolException) {}
    }

    @Test
    fun invalidJsonIsAProtocolError() {
        val body = "not json".toByteArray()
        val frame = ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
        try { Protocol.FrameReader().feed(frame); fail("bad json accepted") } catch (_: Protocol.ProtocolException) {}
    }

    @Test
    fun unicodeNamesSurvive() {
        val out = Protocol.FrameReader().feed(Protocol.encode(Protocol.msg("friend_add", "name" to "বন্ধু_हिन्दी")))
        assertTrue(out[0].getString("name") == "বন্ধু_हिन्दी")
    }
}
