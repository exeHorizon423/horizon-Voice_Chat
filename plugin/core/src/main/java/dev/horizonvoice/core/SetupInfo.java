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

    /** The configured address when there is a real one, otherwise the address the player joined with. */
    public static String resolveHost(String configured, String joinedWith) {
        String c = configured == null ? "" : configured.trim();
        boolean placeholder = c.isEmpty() || c.equals("0.0.0.0") || c.equals("::") || c.equals("your.server.ip");
        if (!placeholder) {
            return c;
        }
        String j = joinedWith == null ? "" : joinedWith.trim();
        return j.isEmpty() ? "" : j;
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
