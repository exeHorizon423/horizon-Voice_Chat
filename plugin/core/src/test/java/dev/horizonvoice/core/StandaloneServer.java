package dev.horizonvoice.core;

import java.util.Collection;
import java.util.List;
import java.util.logging.Logger;

/** Runs the voice server on its own with Alice, Bob and Carol whitelisted. For end-to-end tests without Paper. */
public final class StandaloneServer {
    public static void main(String[] args) throws Exception {
        int tcp = Integer.parseInt(args[0]);
        int udp = Integer.parseInt(args[1]);
        List<String> names = List.of("Alice", "Bob", "Carol");
        PlayerDirectory dir = new PlayerDirectory() {
            public String canonicalName(String n) {
                for (String x : names) {
                    if (x.equalsIgnoreCase(n)) {
                        return x;
                    }
                }
                return null;
            }

            public Collection<String> whitelistedNames() {
                return names;
            }

            public boolean isInGame(String n) {
                return false;
            }
        };
        VoiceConfig cfg = VoiceConfig.of("Standalone", tcp, udp).withBindAddress("127.0.0.1");
        VoiceServer s = new VoiceServer(cfg, dir, Logger.getLogger("HorizonVoice"));
        s.start();
        System.out.println("Voice server listening: TCP " + s.tcpPort() + ", UDP " + s.udpPort());
        Thread.sleep(Long.MAX_VALUE);
    }
}
