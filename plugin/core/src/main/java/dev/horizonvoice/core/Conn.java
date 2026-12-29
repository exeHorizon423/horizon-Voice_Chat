package dev.horizonvoice.core;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * One TCP control connection. Reading runs on its own thread; writing goes through a bounded queue
 * and a writer thread, so a slow phone can never block the code that wants to send to it.
 */
final class Conn {
    static final int MAX_FRAME = 16 * 1024;
    private static final byte[] POISON = new byte[0];

    interface Listener {
        /** Called for each valid JSON object frame. Must not throw. */
        void onFrame(Conn c, Map<String, Object> msg);

        /** Called once when the reader is done. */
        void onClosed(Conn c);
    }

    final Socket socket;
    private final Listener listener;
    private final LinkedBlockingQueue<byte[]> out = new LinkedBlockingQueue<>(256);
    volatile Session session;
    volatile boolean closed;
    private volatile boolean graceful;
    private volatile long idleTimeoutMs;

    Conn(Socket socket, Listener listener, long helloTimeoutMs, long idleTimeoutMs) {
        this.socket = socket;
        this.listener = listener;
        this.idleTimeoutMs = idleTimeoutMs;
        try {
            socket.setSoTimeout((int) helloTimeoutMs);
            socket.setTcpNoDelay(true);
        } catch (IOException e) {
            close();
        }
    }

    /** Called after a successful hello: switch to the longer idle timeout. */
    void loggedIn() {
        try {
            socket.setSoTimeout((int) idleTimeoutMs);
        } catch (IOException e) {
            close();
        }
    }

    void send(Map<String, Object> msg) {
        if (closed) {
            return;
        }
        byte[] frame = frame(msg);
        if (frame == null || !out.offer(frame)) {
            close();
        }
    }

    /** Send an error and close once it has been written. */
    void sendAndClose(Map<String, Object> msg) {
        graceful = true;
        byte[] frame = frame(msg);
        if (closed || frame == null || !out.offer(frame) || !out.offer(POISON)) {
            close();
        }
    }

    private static byte[] frame(Map<String, Object> msg) {
        try {
            byte[] payload = Json.write(msg).getBytes(StandardCharsets.UTF_8);
            return ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
        } catch (RuntimeException e) {
            return null;
        }
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing to do
        }
        out.offer(POISON);
    }

    void writeLoop() {
        try {
            OutputStream os = socket.getOutputStream();
            while (true) {
                byte[] f = out.take();
                if (f == POISON) {
                    break;
                }
                os.write(f);
                os.flush();
            }
        } catch (IOException | InterruptedException e) {
            // connection is gone
        } finally {
            close();
        }
    }

    void readLoop() {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            while (!closed && !graceful) {
                int len = in.readInt();
                if (len <= 0 || len > MAX_FRAME) {
                    sendAndClose(error("bad_frame", "bad frame size"));
                    return;
                }
                byte[] buf = new byte[len];
                int got = 0;
                while (got < len) {
                    int n = in.read(buf, got, len - got);
                    if (n < 0) {
                        break;
                    }
                    got += n;
                }
                if (got < len) {
                    return; // peer closed in the middle of a frame
                }
                Map<String, Object> msg;
                try {
                    msg = Json.parseObject(new String(buf, StandardCharsets.UTF_8));
                } catch (Json.JsonException e) {
                    sendAndClose(error("bad_frame", "invalid json"));
                    return;
                }
                try {
                    listener.onFrame(this, msg);
                } catch (Throwable t) {
                    // a handler bug must never kill the connection loop
                    send(error("bad_frame", "internal error"));
                }
            }
        } catch (SocketTimeoutException e) {
            // idle for too long
        } catch (IOException e) {
            // closed or reset
        } catch (Throwable t) {
            // never propagate
        } finally {
            try {
                listener.onClosed(this);
            } catch (Throwable ignored) {
                // nothing to do
            }
            if (graceful && !closed) {
                if (!out.offer(POISON)) {
                    close();
                }
            } else {
                close();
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
