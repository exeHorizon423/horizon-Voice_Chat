package dev.horizonvoice.paper;

import dev.horizonvoice.core.PlayerDirectory;
import dev.horizonvoice.core.AccountStore;
import dev.horizonvoice.core.FirebaseTokenVerifier;
import dev.horizonvoice.core.VoiceConfig;
import dev.horizonvoice.core.VoiceServer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Thin Paper glue. All voice logic lives in the pure-Java core; this class only starts it, feeds it
 * a snapshot of the whitelist and the online players, and offers one admin command.
 */
public final class HorizonVoicePlugin extends JavaPlugin implements PlayerDirectory {
    // lower-case name -> canonical name. Replaced as a whole, so readers never see a half update.
    private volatile Map<String, String> allowed = Map.of();
    private final Set<String> inGame = ConcurrentHashMap.newKeySet();
    private VoiceServer server;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        refreshSnapshot();
        // The snapshot is built on the main thread; the voice threads only read it.
        getServer().getScheduler().runTaskTimer(this, this::refreshSnapshot, 100L, 100L);
        startServer();
    }

    @Override
    public void onDisable() {
        stopServer();
    }

    private void startServer() {
        stopServer();
        reloadConfig();
        var c = getConfig();
        VoiceConfig cfg = VoiceConfig.of(
                        c.getString("server-name", "Minecraft Server"),
                        c.getInt("tcp-port", 24454),
                        c.getInt("udp-port", 24455))
                .withAllowSecondDevice(c.getBoolean("allow-second-device", false))
                .withFriendsFile(getDataFolder().toPath().resolve("friends.json"));
        try {
            getDataFolder().mkdirs();
            server = new VoiceServer(cfg, this, getLogger());
            String project = c.getString("firebase-project-id", "").trim();
            if (!project.isEmpty()) {
                server.enableGoogleLogin(FirebaseTokenVerifier.google(project),
                        new AccountStore(getDataFolder().toPath().resolve("accounts.txt")));
                getLogger().info("Google sign-in is required (Firebase project " + project + ").");
            }
            server.start();
            getLogger().info("Voice server listening: TCP " + server.tcpPort() + ", UDP " + server.udpPort()
                    + " (players use " + c.getString("public-ip", "?") + ")");
        } catch (IOException | RuntimeException e) {
            server = null;
            getLogger().severe("Could not start the voice server: " + e.getMessage()
                    + ". Check that the ports are free and allowed by your host.");
        }
    }

    private void stopServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    /** Runs on the main thread. */
    private void refreshSnapshot() {
        Map<String, String> next = new ConcurrentHashMap<>();
        Collection<? extends OfflinePlayer> source;
        if (Bukkit.hasWhitelist()) {
            source = Bukkit.getWhitelistedPlayers();
        } else {
            source = List.of(Bukkit.getOfflinePlayers());
        }
        for (OfflinePlayer p : source) {
            if (p.getName() != null) {
                next.put(p.getName().toLowerCase(Locale.ROOT), p.getName());
            }
        }
        Set<String> online = new java.util.HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            next.put(p.getName().toLowerCase(Locale.ROOT), p.getName());
            online.add(p.getName());
        }
        allowed = next;
        inGame.retainAll(online);
        inGame.addAll(online);
    }

    // ---- PlayerDirectory: called from voice threads, must be fast and thread-safe ----

    @Override
    public String canonicalName(String name) {
        return name == null ? null : allowed.get(name.toLowerCase(Locale.ROOT));
    }

    @Override
    public Collection<String> whitelistedNames() {
        return new ArrayList<>(allowed.values());
    }

    @Override
    public boolean isInGame(String canonicalName) {
        return inGame.contains(canonicalName);
    }

    // ---- /horizonvoice ----

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                startServer();
                sender.sendMessage(server != null ? "Horizon Voice restarted." : "Horizon Voice failed to start, see the console.");
            }
            case "unlink" -> {
                var accounts = server == null ? null : server.accounts();
                if (accounts == null) {
                    sender.sendMessage("Google sign-in is not turned on (firebase-project-id is empty).");
                } else if (args.length < 2) {
                    sender.sendMessage("Usage: /horizonvoice unlink <player name>");
                } else if (accounts.unlink(args[1])) {
                    sender.sendMessage(args[1] + " is free again: the next Google account that signs in with this name owns it.");
                } else {
                    sender.sendMessage("No Google account is linked to " + args[1] + ".");
                }
            }
            case "status" -> {
                if (server == null) {
                    sender.sendMessage("Horizon Voice is not running.");
                } else {
                    sender.sendMessage("Horizon Voice running. TCP " + server.tcpPort() + ", UDP " + server.udpPort()
                            + ", phones connected: " + server.onlineCount() + " " + server.onlineNames());
                }
            }
            default -> sender.sendMessage("Usage: /horizonvoice <status|reload>");
        }
        return true;
    }
}
