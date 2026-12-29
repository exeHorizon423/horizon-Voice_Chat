package dev.horizonvoice.app

import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer

/** Control-channel framing from docs/PROTOCOL.md: u32 big-endian length + UTF-8 JSON. No Android types. */
object Protocol {
    const val MAX_FRAME = 16 * 1024
    const val PROTO_VERSION = 1

    class ProtocolException(message: String) : Exception(message)

    fun encode(obj: JSONObject): ByteArray {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        if (body.size > MAX_FRAME) throw ProtocolException("frame too large")
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    fun msg(type: String, vararg pairs: Pair<String, Any>): JSONObject {
        val o = JSONObject()
        o.put("t", type)
        for ((k, v) in pairs) o.put(k, v)
        return o
    }

    fun hello(name: String, device: String, idToken: String? = null): JSONObject {
        val m = msg("hello", "name" to name, "proto" to PROTO_VERSION, "device" to device)
        if (!idToken.isNullOrEmpty()) m.put("id_token", idToken)
        return m
    }

    /** Collects bytes and returns every complete frame; keeps partial data for the next call. */
    class FrameReader {
        private var buf = ByteArray(0)

        fun feed(bytes: ByteArray, len: Int = bytes.size): List<JSONObject> {
            buf += bytes.copyOf(len)
            val out = ArrayList<JSONObject>()
            while (buf.size >= 4) {
                val n = ByteBuffer.wrap(buf, 0, 4).int
                if (n <= 0 || n > MAX_FRAME) throw ProtocolException("bad frame length $n")
                if (buf.size < 4 + n) break
                val text = String(buf, 4, n, Charsets.UTF_8)
                buf = buf.copyOfRange(4 + n, buf.size)
                try {
                    out.add(JSONObject(text))
                } catch (e: JSONException) {
                    throw ProtocolException("bad json")
                }
            }
            return out
        }
    }
}
