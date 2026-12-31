package dev.horizonvoice.core;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The control connection of one logged-in phone. It is not a socket: the frames (u32 length +
 * JSON, as always) travel over a {@link ReliableStream} that runs on the same UDP port as the
 * voice. Frames are handled one after another on the server's executor, never on the UDP thread.
 */
final class Conn {
    static final int MAX_FRAME = 16 * 1024;

    interface Listener {
        /** Called for each valid JSON object frame. Must not throw. */
        void onFrame(Conn c, Map<String, Object> msg);

        /** Called once when the connection ends. */
        void onClosed(Conn c);
    }

    final ReliableStream stream;
    private final Listener listener;
    private final Executor exec;
    private final ConcurrentLinkedQueue<Map<String, Object>> inbox = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    private byte[] inbuf = new byte[0];
    private boolean badInput;

    volatile Session session;
    volatile boolean closed;
    /** Set by sendAndClose: the server closes this connection shortly after. */
    volatile long closeAtMs;
    /** Where control datagrams for this phone go (the source of its latest control packet). */
    volatile InetSocketAddress ctrlAddr;
    volatile long lastSeenMs;

    Conn(Listener listener, Executor exec, ReliableStream.Out out, InetSocketAddress addr, long now) {
        this.listener = listener;
        this.exec = exec;
        this.stream = new ReliableStream(out);
        this.ctrlAddr = addr;
        this.lastSeenMs = now;
    }

    static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    void send(Map<String, Object> msg) {
        if (closed) {
            return;
        }
        byte[] frame = frame(msg);
        if (frame == null || !stream.write(frame, now())) {
            close();
        }
    }

    /** Send an error and close shortly after, so the phone has time to receive it. */
    void sendAndClose(Map<String, Object> msg) {
        send(msg);
        closeAtMs = now() + 1500;
    }

    private static byte[] frame(Map<String, Object> msg) {
        try {
            byte[] payload = Json.write(msg).getBytes(StandardCharsets.UTF_8);
            return ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** In-order bytes of the phone's stream arrived (called on the UDP thread). */
    synchronized void receive(byte[] bytes) {
        if (bytes.length == 0 || badInput || closed) {
            return;
        }
        byte[] all = new byte[inbuf.length + bytes.length];
        System.arraycopy(inbuf, 0, all, 0, inbuf.length);
        System.arraycopy(bytes, 0, all, inbuf.length, bytes.length);
        int pos = 0;
        List<Map<String, Object>> frames = new ArrayList<>();
        while (all.length - pos >= 4) {
            int len = ByteBuffer.wrap(all, pos, 4).getInt();
            if (len <= 0 || len > MAX_FRAME) {
                badInput = true;
                sendAndClose(error("bad_frame", "bad frame size"));
                break;
            }
            if (all.length - pos - 4 < len) {
                break;
            }
            try {
                frames.add(Json.parseObject(new String(all, pos + 4, len, StandardCharsets.UTF_8)));
            } catch (Json.JsonException e) {
                badInput = true;
                sendAndClose(error("bad_frame", "invalid json"));
                break;
            }
            pos += 4 + len;
        }
        inbuf = badInput ? new byte[0] : java.util.Arrays.copyOfRange(all, pos, all.length);
        inbox.addAll(frames);
        if (!frames.isEmpty()) {
            schedule();
        }
    }

    private void schedule() {
        if (draining.compareAndSet(false, true)) {
            try {
                exec.execute(this::drain);
            } catch (RejectedExecutionException e) {
                draining.set(false);
            }
        }
    }

    private void drain() {
        try {
            Map<String, Object> m;
            while ((m = inbox.poll()) != null) {
                if (closed) {
                    return;
                }
                try {
                    listener.onFrame(this, m);
                } catch (Throwable t) {
                    // a handler bug must never kill the connection
                    send(error("bad_frame", "internal error"));
                }
            }
        } finally {
            draining.set(false);
            if (!inbox.isEmpty()) {
                schedule();
            }
        }
    }

    void close() {
        closed = true;
        if (ended.compareAndSet(false, true)) {
            try {
                listener.onClosed(this);
            } catch (Throwable ignored) {
                // nothing to do
            }
        }
    }

    static Map<String, Object> error(String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "error");
        m.put("code", code);
        m.put("msg", msg);
        return m;
    }
}
