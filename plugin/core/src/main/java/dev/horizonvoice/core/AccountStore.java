package dev.horizonvoice.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which Google account owns which player name. One account owns one name and one name belongs to
 * one account; whoever signs in first with a name keeps it until an admin runs {@code unlink}.
 */
public final class AccountStore {
    private final Path file;
    private final Map<String, String> uidToName = new HashMap<>();
    private final Map<String, String> nameToUid = new HashMap<>();

    public AccountStore(Path file) {
        this.file = file;
        if (file != null && Files.isRegularFile(file)) {
            try {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String[] f = line.split("\t");
                    if (f.length == 2 && !f[0].isEmpty() && !f[1].isEmpty()) {
                        uidToName.put(f[0], f[1]);
                        nameToUid.put(f[1].toLowerCase(Locale.ROOT), f[0]);
                    }
                }
            } catch (IOException ignored) {
                // start empty rather than refuse to run
            }
        }
    }

    /** Result of a login: {@code ok}, or an error code with the name already in use where it helps. */
    public record Claim(String code, String name) {
        public boolean ok() {
            return code == null;
        }
    }

    /** Bind {@code uid} to {@code name} if both are free, or confirm they already belong together. */
    public synchronized Claim claim(String uid, String name) {
        String key = name.toLowerCase(Locale.ROOT);
        String boundUid = nameToUid.get(key);
        String boundName = uidToName.get(uid);
        if (uid.equals(boundUid)) {
            return new Claim(null, boundName);
        }
        if (boundUid != null) {
            return new Claim("name_taken", name);
        }
        if (boundName != null) {
            return new Claim("account_has_name", boundName);
        }
        uidToName.put(uid, name);
        nameToUid.put(key, uid);
        save();
        return new Claim(null, name);
    }

    /** Free a name so another account can take it. Returns true when something was removed. */
    public synchronized boolean unlink(String name) {
        String uid = nameToUid.remove(name.toLowerCase(Locale.ROOT));
        if (uid == null) {
            return false;
        }
        uidToName.remove(uid);
        save();
        return true;
    }

    public synchronized int size() {
        return uidToName.size();
    }

    private void save() {
        if (file == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : new TreeMap<>(uidToName).entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {
            // the binding still holds in memory until restart
        }
    }
}
