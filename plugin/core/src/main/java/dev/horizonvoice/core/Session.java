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
    /** The hello nonce this session was created from: a repeated hello gets the same welcome again. */
    String helloNonce = "";
    /** Cached welcome frame (plaintext hello reply) for repeated hellos. */
    volatile byte[] welcomeDatagram;
    /** Separate token bucket for control packets (segments, acks): 60 per second, burst 120. */
    private double ctrlTokens = 120;
    private long ctrlLastNs = System.nanoTime();
    final AtomicLong sendCounter = new AtomicLong(0);
    volatile Call call;
    /** The live group voice room this phone is in, or null. Changed only under the server lock. */
    volatile Room room;
    /** This phone's number inside its room (0..63); other phones tell speakers apart by it. */
    volatile int slot;
    /** Wrong group passwords typed on this connection: count and when the current minute started. */
    int passFails;
    long passFailSince;

    // replay windows (64 packets): [0] voice counters, [1] control counters (bit 63 set)
    private final long[] highest = {-1, -1};
    private final long[] bitmap = new long[2];
    /** Counter for the packets the server sends on the control channel (bit 63 is added on the wire). */
    final AtomicLong ctrlCounter = new AtomicLong(0);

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
    synchronized boolean replayCheck(long raw) {
        int w = raw < 0 ? 1 : 0;
        long counter = raw & Long.MAX_VALUE;
        if (highest[w] < 0 || counter > highest[w]) {
            return true;
        }
        long diff = highest[w] - counter;
        if (diff >= 64) {
            return false;
        }
        return ((bitmap[w] >>> diff) & 1L) == 0;
    }

    /** Record an authenticated counter. Returns false if it turned out to be a replay. */
    synchronized boolean replayCommit(long raw) {
        if (!replayCheck(raw)) {
            return false;
        }
        int w = raw < 0 ? 1 : 0;
        long counter = raw & Long.MAX_VALUE;
        if (highest[w] < 0) {
            highest[w] = counter;
            bitmap[w] = 1L;
        } else if (counter > highest[w]) {
            long shift = counter - highest[w];
            bitmap[w] = shift >= 64 ? 1L : ((bitmap[w] << shift) | 1L);
            highest[w] = counter;
        } else {
            bitmap[w] |= 1L << (highest[w] - counter);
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

    synchronized boolean allowControl() {
        long now = System.nanoTime();
        ctrlTokens = Math.min(120, ctrlTokens + (now - ctrlLastNs) / 1e9 * 60);
        ctrlLastNs = now;
        if (ctrlTokens >= 1.0) {
            ctrlTokens -= 1.0;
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

    /** A live voice room of a group: everyone in it hears everyone else. */
    static final class Room {
        final String groupId;
        final java.util.List<Session> members = new java.util.concurrent.CopyOnWriteArrayList<>();

        Room(String groupId) {
            this.groupId = groupId;
        }

        /** Smallest slot number nobody in the room uses. Caller holds the server lock. */
        int freeSlot() {
            for (int i = 0; i < 64; i++) {
                boolean used = false;
                for (Session m : members) {
                    if (m.slot == i) {
                        used = true;
                        break;
                    }
                }
                if (!used) {
                    return i;
                }
            }
            return -1;
        }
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
