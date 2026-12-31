package dev.horizonvoice.core;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/**
 * A tiny reliable byte stream on top of unreliable datagrams (one per direction, per session).
 *
 * <p>Wire form of the plaintext that is then encrypted like every other packet:
 * <ul>
 *   <li>segment: {@code 3, u64 offset, data...} (at most {@link #SEGMENT} bytes of data)</li>
 *   <li>ack: {@code 4, u64 next} where {@code next} is the first byte the receiver still misses</li>
 * </ul>
 * The sender keeps at most {@link #WINDOW} bytes in flight and, when the oldest byte has not been
 * acknowledged for {@link #RTO_MS}, sends everything from there again (go-back-N). The receiver
 * keeps out-of-order segments, delivers bytes in order and answers every segment with an ack.
 *
 * <p>Time is passed in, so tests can run it on a simulated clock. All methods are synchronized.
 */
final class ReliableStream {
    static final int SEGMENT = 1000;
    static final int WINDOW = 32 * SEGMENT;
    static final int RECV_WINDOW = 64 * SEGMENT;
    static final long RTO_MS = 300;
    /** No acknowledged progress for this long means the peer is gone. */
    static final long DEAD_MS = 15_000;
    static final int MAX_PENDING = 256 * 1024;
    static final int KIND_SEGMENT = 3;
    static final int KIND_ACK = 4;

    /** Receives plaintext datagrams that must be encrypted and sent to the peer. */
    interface Out {
        void send(byte[] plaintext);
    }

    private final Out out;

    // sender
    private byte[] buf = new byte[0];   // bytes from offset base on
    private long base;                  // first unacknowledged byte
    private long nextSend;              // first byte not sent yet
    private long lastTx;                // when the oldest unacknowledged byte was last sent
    private long lastProgress;          // when base last moved (or the stream last became busy)
    private boolean dead;

    // receiver
    private long rcvNext;
    private final TreeMap<Long, byte[]> pending = new TreeMap<>();

    ReliableStream(Out out) {
        this.out = out;
    }

    // ------------------------------------------------------------ sending

    /** Queue bytes for the peer. Returns false when the stream is dead or too far behind. */
    synchronized boolean write(byte[] data, long now) {
        if (dead || buf.length + data.length > MAX_PENDING) {
            dead = true;
            return false;
        }
        if (base == nextSend && buf.length == 0) {
            lastProgress = now; // idle until now: the "no progress" clock starts here
        }
        byte[] n = Arrays.copyOf(buf, buf.length + data.length);
        System.arraycopy(data, 0, n, buf.length, data.length);
        buf = n;
        pump(now);
        return true;
    }

    private void pump(long now) {
        while (nextSend - base < WINDOW && nextSend - base < buf.length) {
            int from = (int) (nextSend - base);
            int len = Math.min(SEGMENT, buf.length - from);
            byte[] p = new byte[1 + 8 + len];
            p[0] = KIND_SEGMENT;
            putLong(p, 1, nextSend);
            System.arraycopy(buf, from, p, 9, len);
            if (nextSend == base) {
                lastTx = now;
            }
            nextSend += len;
            out.send(p);
        }
    }

    synchronized void onAck(long next, long now) {
        if (next <= base || next > base + buf.length) {
            return;
        }
        int drop = (int) (next - base);
        buf = Arrays.copyOfRange(buf, drop, buf.length);
        base = next;
        if (nextSend < base) {
            nextSend = base;
        }
        lastProgress = now;
        lastTx = now;
        pump(now);
    }

    /** Call every ~100 ms. Returns false when the peer has stopped answering for good. */
    synchronized boolean tick(long now) {
        if (dead) {
            return false;
        }
        if (buf.length > 0) {
            if (now - lastProgress > DEAD_MS) {
                dead = true;
                return false;
            }
            if (now - lastTx >= RTO_MS) {
                nextSend = base; // go back and send the window again
                lastTx = now;
                pump(now);
            }
        }
        return true;
    }

    /** Bytes written but not yet acknowledged. */
    synchronized int unacked() {
        return buf.length;
    }

    // ------------------------------------------------------------ receiving

    /**
     * A segment arrived. Returns the bytes that became deliverable in order (possibly empty) and
     * sends an ack.
     */
    synchronized byte[] onSegment(long offset, byte[] d, int off, int len) {
        byte[] result = new byte[0];
        if (len > 0 && offset >= 0 && offset < rcvNext + RECV_WINDOW) {
            if (offset + len > rcvNext) {
                if (offset <= rcvNext) {
                    int skip = (int) (rcvNext - offset);
                    result = Arrays.copyOfRange(d, off + skip, off + len);
                    rcvNext += result.length;
                    // pull in whatever the gap was holding back
                    while (!pending.isEmpty()) {
                        Map.Entry<Long, byte[]> e = pending.firstEntry();
                        long o = e.getKey();
                        byte[] seg = e.getValue();
                        if (o > rcvNext) {
                            break;
                        }
                        pending.pollFirstEntry();
                        if (o + seg.length > rcvNext) {
                            int s2 = (int) (rcvNext - o);
                            byte[] add = Arrays.copyOfRange(seg, s2, seg.length);
                            byte[] n = Arrays.copyOf(result, result.length + add.length);
                            System.arraycopy(add, 0, n, result.length, add.length);
                            result = n;
                            rcvNext += add.length;
                        }
                    }
                } else if (pending.size() < 128) {
                    pending.merge(offset, Arrays.copyOfRange(d, off, off + len),
                            (a, b) -> a.length >= b.length ? a : b);
                }
            }
        }
        byte[] ack = new byte[9];
        ack[0] = KIND_ACK;
        putLong(ack, 1, rcvNext);
        out.send(ack);
        return result;
    }

    // ------------------------------------------------------------ helpers

    static void putLong(byte[] b, int off, long v) {
        for (int i = 7; i >= 0; i--) {
            b[off + i] = (byte) v;
            v >>>= 8;
        }
    }

    static long getLong(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[off + i] & 0xffL);
        }
        return v;
    }
}
