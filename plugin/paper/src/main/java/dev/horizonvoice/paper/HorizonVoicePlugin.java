package dev.horizonvoice.paper;

import dev.horizonvoice.core.PlayerDirectory;
import dev.horizonvoice.core.SetupInfo;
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
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Thin Paper glue. All voice logic lives in the pure-Java core; this class only starts it, feeds it
 * a snapshot of the whitelist and the online players, and offers one admin command.
 */
public final class HorizonVoicePlugin extends JavaPlugin implements PlayerDirectory, Listener {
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
        getServer().getPluginManager().registerEvents(this, this);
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
                        SetupInfo.resolvePort(c.getString("udp-port", "auto"), getServer().getPort()))
                .withAllowSecondDevice(c.getBoolean("allow-second-device", false))
                .withFriendsFile(getDataFolder().toPath().resolve("friends.json"));
        try {
            getDataFolder().mkdirs();
            server = new VoiceServer(cfg, this, getLogger());
            server.start();
            String shown = SetupInfo.resolveHost(configuredHost(), null);
            getLogger().info("Voice server listening on UDP port " + server.udpPort()
                    + (shown.isEmpty() ? " (players see the address they joined with)" : " (players use " + shown + ")"));
        } catch (IOException | RuntimeException e) {
            server = null;
            getLogger().severe("Could not start the voice server: " + e.getMessage()
                    + ". Check that the UDP port is free and allowed by your host (udp-port in config.yml).");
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

    // ---- the "how to set up the app" message ----

    /** A player who has never been on this server before gets the message, and nobody else does. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        if (p.hasPlayedBefore() || !getConfig().getBoolean("show-to-new-players", true)) {
            return;
        }
        // A moment later, so it is not buried under the join messages.
        getServer().getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                p.sendMessage(setupMessage(p));
                // The chat is hidden until it is opened, so tell the player to open it.
                p.showTitle(net.kyori.adventure.title.Title.title(
                        Component.text("Voice chat", NamedTextColor.YELLOW),
                        Component.text("Open the chat to see the setup details", NamedTextColor.WHITE),
                        net.kyori.adventure.title.Title.Times.times(
                                java.time.Duration.ofMillis(500),
                                java.time.Duration.ofSeconds(6),
                                java.time.Duration.ofMillis(1000))));
            }
        }, 40L);
    }

    private String hostFor(CommandSender who) {
        String joined = null;
        if (who instanceof Player p && p.getVirtualHost() != null) {
            joined = p.getVirtualHost().getHostString();
        }
        return SetupInfo.resolveHost(configuredHost(), joined);
    }

    /** public-host, or the old public-ip key. */
    private String configuredHost() {
        var c = getConfig();
        return SetupInfo.firstConfigured(c.getString("public-host", ""), c.getString("public-ip", ""));
    }

    /** One line: a white label and a white value; clicking the value copies it. */
    private static Component copyLine(String label, String value) {
        Component v = Component.text(value, NamedTextColor.WHITE)
                .clickEvent(ClickEvent.copyToClipboard(value))
                .hoverEvent(HoverEvent.showText(Component.text("Click to copy", NamedTextColor.WHITE)));
        return Component.text(label + ": ", NamedTextColor.WHITE).append(v);
    }

    /** App name, the project link in yellow, then the server name, the address and the one UDP port. */
    Component setupMessage(CommandSender who) {
        var c = getConfig();
        String name = c.getString("app-name", "Horizon Voice Chat");
        String url = SetupInfo.urlOrDefault(c.getString("app-url", ""));
        int udp = server != null ? server.udpPort() : SetupInfo.resolvePort(c.getString("udp-port", "auto"), getServer().getPort());
        String serverName = c.getString("server-name", "").trim();
        String host = hostFor(who);

        Component link = Component.text(url, NamedTextColor.YELLOW, TextDecoration.UNDERLINED);
        if (SetupInfo.isWebUrl(url)) {
            link = link.clickEvent(ClickEvent.openUrl(url.trim()))
                    .hoverEvent(HoverEvent.showText(Component.text("Click to open in your browser", NamedTextColor.WHITE)));
        }
        return Component.empty()
                .append(Component.text(name, NamedTextColor.WHITE, TextDecoration.BOLD))
                .append(Component.newline())
                .append(link)
                .append(Component.newline())
                .append(serverName.isEmpty() ? Component.empty()
                        : Component.text("Server: " + serverName, NamedTextColor.WHITE).append(Component.newline()))
                .append(copyLine("IP", host.isEmpty() ? "(ask the server owner)" : host))
                .append(Component.newline())
                .append(copyLine("Port (UDP)", String.valueOf(udp)))
                .append(Component.newline())
                .append(Component.text("Click a value to copy it, then enter it in the app.", NamedTextColor.WHITE));
    }

    // ---- /horizonvoice and /voice ----

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("voice")) {
            sender.sendMessage(setupMessage(sender)); // anyone may run this; it shows the same message again
            return true;
        }
        String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                startServer();
                sender.sendMessage(server != null ? "Horizon Voice restarted." : "Horizon Voice failed to start, see the console.");
            }
            case "status" -> {
                if (server == null) {
                    sender.sendMessage("Horizon Voice is not running.");
                } else {
                    sender.sendMessage("Horizon Voice running on UDP port " + server.udpPort()
                            + ", phones connected: " + server.onlineCount() + " " + server.onlineNames());
                }
            }
            default -> sender.sendMessage("Usage: /horizonvoice <status|reload>");
        }
        return true;
    }
}
