package dev.horizonvoice.core;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicLong;

/** One logged-in phone: control connection, voice key, UDP address, replay and rate state. */
final class Session {
    static final int RATE_PER_SECOND = 100;

    final int id;
    final String name;      // canonical name
    final String key;       // lower-case name
    final String device;
    final byte[] aeadKey;
    final Conn conn;

    volatile InetSocketAddress udpAddr;
    final AtomicLong sendCounter = new AtomicLong(0);
    volatile Call call;

    // replay window (64 packets)
    private long highest = -1;
    private long bitmap;

    // token bucket
    private double tokens = RATE_PER_SECOND;
    private long lastNs = System.nanoTime();

    Session(int id, String name, String key, String device, byte[] aeadKey, Conn conn) {
        this.id = id;
        this.name = name;
        this.key = key;
        this.device = device;
        this.aeadKey = aeadKey;
        this.conn = conn;
    }

    /** True when the counter has not been seen and is not older than the window. */
    synchronized boolean replayCheck(long counter) {
        if (counter < 0) {
            return false;
        }
        if (highest < 0 || counter > highest) {
            return true;
        }
        long diff = highest - counter;
        if (diff >= 64) {
            return false;
        }
        return ((bitmap >>> diff) & 1L) == 0;
    }

    /** Record an authenticated counter. Returns false if it turned out to be a replay. */
    synchronized boolean replayCommit(long counter) {
        if (!replayCheck(counter)) {
            return false;
        }
        if (highest < 0) {
            highest = counter;
            bitmap = 1L;
        } else if (counter > highest) {
            long shift = counter - highest;
            bitmap = shift >= 64 ? 1L : ((bitmap << shift) | 1L);
            highest = counter;
        } else {
            bitmap |= 1L << (highest - counter);
        }
        return true;
    }

    /** Token bucket: 100 packets per second, burst 100. */
    synchronized boolean allow() {
        long now = System.nanoTime();
        tokens = Math.min(RATE_PER_SECOND, tokens + (now - lastNs) / 1e9 * RATE_PER_SECOND);
        lastNs = now;
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    /** The other side of an active call, or null. */
    Session partner() {
        Call c = call;
        if (c == null || !c.active) {
            return null;
        }
        return c.a == this ? c.b : c.a;
    }

    /** A 1:1 call between two sessions. Fields are changed only under the server lock. */
    static final class Call {
        final Session a; // caller
        final Session b; // callee
        volatile boolean active;
        boolean done;
        java.util.concurrent.ScheduledFuture<?> timer;

        Call(Session a, Session b) {
            this.a = a;
            this.b = b;
        }
    }
}
