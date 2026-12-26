package dev.horizonvoice.core;

import java.nio.file.Path;

/**
 * Settings of the voice server.
 *
 * @param serverName        name shown in the app
 * @param bindAddress       local address to bind; empty means all addresses
 * @param tcpPort           control port (0 = pick a free one, used by tests)
 * @param udpPort           voice port (0 = pick a free one, used by tests)
 * @param allowSecondDevice let the same player log in from a second phone
 * @param friendsFile       where friendships are saved; null keeps them in memory only
 * @param ringTimeoutMs     how long a call rings before it ends
 * @param idleTimeoutMs     a logged-in control connection with no frame for this long is closed
 * @param helloTimeoutMs    a new connection must send {@code hello} within this time
 */
public record VoiceConfig(
        String serverName,
        String bindAddress,
        int tcpPort,
        int udpPort,
        boolean allowSecondDevice,
        Path friendsFile,
        long ringTimeoutMs,
        long idleTimeoutMs,
        long helloTimeoutMs) {

    public static VoiceConfig of(String serverName, int tcpPort, int udpPort) {
        return new VoiceConfig(serverName, "", tcpPort, udpPort, false, null, 30_000, 60_000, 10_000);
    }

    public VoiceConfig withAllowSecondDevice(boolean v) {
        return new VoiceConfig(serverName, bindAddress, tcpPort, udpPort, v, friendsFile, ringTimeoutMs, idleTimeoutMs, helloTimeoutMs);
    }

    public VoiceConfig withFriendsFile(Path p) {
        return new VoiceConfig(serverName, bindAddress, tcpPort, udpPort, allowSecondDevice, p, ringTimeoutMs, idleTimeoutMs, helloTimeoutMs);
    }

    public VoiceConfig withBindAddress(String a) {
        return new VoiceConfig(serverName, a, tcpPort, udpPort, allowSecondDevice, friendsFile, ringTimeoutMs, idleTimeoutMs, helloTimeoutMs);
    }

    public VoiceConfig withTimeouts(long ringMs, long idleMs, long helloMs) {
        return new VoiceConfig(serverName, bindAddress, tcpPort, udpPort, allowSecondDevice, friendsFile, ringMs, idleMs, helloMs);
    }
}
