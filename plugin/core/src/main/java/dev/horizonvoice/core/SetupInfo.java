package dev.horizonvoice.core;

import java.util.Locale;

/**
 * Small pure helpers for the "how to set up the app" message the plugin shows to new players.
 * Kept out of the Paper glue so they can be tested without a server.
 */
public final class SetupInfo {
    /** The project page shown when the owner has not set one. */
    public static final String DEFAULT_URL = "https://github.com/exeHorizon423/horizon-Voice_Chat";

    private SetupInfo() {}

    private static boolean placeholder(String c) {
        return c.isEmpty() || c.equals("0.0.0.0") || c.equals("::") || c.equals("your.server.ip");
    }

    /** True for a plain number address: dotted IPv4 (1.2.3.4) or anything with a colon (IPv6). */
    public static boolean isNumericAddress(String h) {
        if (h == null) {
            return false;
        }
        String t = h.trim();
        if (t.indexOf(':') >= 0) {
            return true;
        }
        String[] parts = t.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                if (!Character.isDigit(p.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The address to show. The owner's setting wins (a name or a number, whatever they wrote). Without
     * one, the name the player typed to join is shown; a number address is never shown on its own,
     * so the result is empty then (the message says to ask the server owner).
     */
    public static String resolveHost(String configured, String joinedWith) {
        String c = configured == null ? "" : configured.trim();
        if (!placeholder(c)) {
            return c;
        }
        String j = joinedWith == null ? "" : joinedWith.trim();
        while (j.endsWith(".")) {
            j = j.substring(0, j.length() - 1);
        }
        return j.isEmpty() || isNumericAddress(j) ? "" : j;
    }

    /** The first real address of the new key (public-host) and the old key (public-ip). */
    public static String firstConfigured(String publicHost, String publicIp) {
        String h = publicHost == null ? "" : publicHost.trim();
        if (!placeholder(h)) {
            return h;
        }
        return publicIp == null ? "" : publicIp.trim();
    }

    /** The UDP port from the config value: "auto" (or empty, 0, nonsense) means the server's own port. */
    public static int resolvePort(String raw, int serverPort) {
        String r = raw == null ? "" : raw.trim();
        try {
            int v = Integer.parseInt(r);
            if (v >= 1 && v <= 65535) {
                return v;
            }
        } catch (NumberFormatException ignored) {
            // "auto" or anything else
        }
        return serverPort;
    }

    /** True for a web address a chat click may open. Nothing else is made clickable. */
    public static boolean isWebUrl(String url) {
        if (url == null) {
            return false;
        }
        String u = url.trim().toLowerCase(Locale.ROOT);
        return (u.startsWith("https://") || u.startsWith("http://")) && u.length() > 8 && u.indexOf(' ') < 0;
    }

    /** The URL to show: the configured one, or the project page when none is set. */
    public static String urlOrDefault(String configured) {
        String c = configured == null ? "" : configured.trim();
        return c.isEmpty() ? DEFAULT_URL : c;
    }
}
