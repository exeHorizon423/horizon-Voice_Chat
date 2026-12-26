package dev.horizonvoice.core;

import java.util.Collection;

/**
 * What the voice server needs to know about the Minecraft server. The Paper plugin implements this
 * with a snapshot that is refreshed on the main thread, so every method here must be fast and safe
 * to call from any thread.
 */
public interface PlayerDirectory {
    /**
     * Canonical (correctly capitalised) name of a whitelisted player, matched case-insensitively,
     * or {@code null} when the name is not allowed.
     */
    String canonicalName(String name);

    /** Names of all players that are allowed to use voice. */
    Collection<String> whitelistedNames();

    /** True when this player is currently online in the game. */
    boolean isInGame(String canonicalName);
}
