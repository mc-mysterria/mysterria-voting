package net.mysterria.voting.claims;

import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Persisted record of the vote-menu services each player has already claimed a reward from,
 * stored in {@code claims.yml} as {@code claims.<player uuid>.<service>: <epoch millis>}, with the claims whose reward
 * was still on its way listed under {@code undelivered}.
 */
public final class VoteClaimStore {
    private final JavaPlugin plugin;
    private final File file;
    private final Map<String, Long> claims = new HashMap<>();
    /** Claims whose reward has not been handed out yet. */
    private final Set<String> undelivered = new HashSet<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> new Thread(task, "MysterriaVoting-Claims"));
    /** False when claims.yml exists but could not be read; claims are then refused. */
    private boolean available = true;

    public VoteClaimStore(JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "claims.yml");
        if (!file.exists()) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException failure) {
            available = false;
            plugin.getLogger().log(Level.SEVERE, "Could not read claims.yml; vote rewards are paused until it is fixed", failure);
            return;
        }
        ConfigurationSection root = yaml.getConfigurationSection("claims");
        if (root != null) {
            for (String key : root.getKeys(true)) {
                if (!root.isConfigurationSection(key)) {
                    claims.put(key, root.getLong(key));
                }
            }
        }
        for (String key : yaml.getStringList("undelivered")) {
            plugin.getLogger().warning("The server crashed while a vote reward was handed out, check whether the player got it: " + key);
        }
    }

    public boolean isAvailable() {
        return available;
    }

    /** Epoch millis of the player's claim for a service, or null when unclaimed. */
    public Long claimedAt(UUID playerId, String service) {
        return claims.get(key(playerId, service));
    }

    /**
     * Saves a new claim, then hands out its reward on the main thread. Does nothing if unavailable or already claimed;
     * the claim is dropped again if it could not be saved or the player has left before the reward.
     */
    public void claim(UUID playerId, String service, long claimedAt, Consumer<Player> reward) {
        String key = key(playerId, service);
        if (!available || claims.containsKey(key)) {
            return;
        }
        claims.put(key, claimedAt);
        undelivered.add(key);
        save(saved -> {
            undelivered.remove(key);
            Player player = Bukkit.getPlayer(playerId);
            if (saved && player != null) {
                reward.accept(player);
                save(done -> {});
                return;
            }
            claims.remove(key);
            save(done -> {});
        });
    }

    /** Finishes the queued writes and drops the claims the stop left without a reward. */
    public void close() {
        writer.close();
        if (undelivered.isEmpty()) {
            return;
        }
        claims.keySet().removeAll(undelivered);
        write(claims, Set.of());
    }

    private void save(Consumer<Boolean> then) {
        Map<String, Long> copy = new HashMap<>(claims);
        Set<String> open = Set.copyOf(undelivered);
        writer.execute(() -> {
            boolean saved = write(copy, open);
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> then.accept(saved));
            }
        });
    }

    private boolean write(Map<String, Long> claims, Set<String> undelivered) {
        try {
            replaceFile(claims, undelivered);
            return true;
        } catch (IOException failure) {
            plugin.getLogger().log(Level.SEVERE, "Could not save claims.yml; vote reward not dispensed", failure);
            return false;
        }
    }

    private void replaceFile(Map<String, Long> claims, Set<String> undelivered) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        claims.forEach((key, at) -> yaml.set("claims." + key, at));
        if (!undelivered.isEmpty()) {
            yaml.set("undelivered", List.copyOf(undelivered));
        }
        File temp = new File(file.getPath() + ".tmp");
        yaml.save(temp);
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String key(UUID playerId, String service) {
        return playerId + "." + service;
    }
}
