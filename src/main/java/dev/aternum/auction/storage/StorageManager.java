package dev.aternum.auction.storage;

import dev.aternum.auction.AternumAuctionPlugin;
import dev.aternum.auction.model.AuctionItem;
import dev.aternum.auction.model.Payout;
import dev.aternum.auction.model.Transaction;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Persistence facade. Critical operations (reservation, claim/payout pickup,
 * listing creation and bid updates) are executed synchronously so a crash or
 * a database error cannot silently lose money or items. Non-critical writes
 * such as history are queued on a single writer thread.
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class StorageManager {
    private final AternumAuctionPlugin plugin;
    private final Map<UUID, Integer> limitCache = new ConcurrentHashMap<>();
    private Storage storage;
    private ExecutorService writer;

    public StorageManager(AternumAuctionPlugin plugin) {
        this.plugin = plugin;
    }

    public void init() {
        try {
            storage = create();
            storage.init();
            if (!storage.healthy()) throw new IllegalStateException("Storage health check failed");
        } catch (Exception exception) {
            plugin.getLogger().severe("Storage initialization failed: " + exception.getMessage());
            if (!plugin.getConfig().getBoolean("storage.fallback-to-yaml", false)) {
                closeQuietly();
                throw new IllegalStateException("Configured storage is unavailable. "
                        + "Fix the database or enable storage.fallback-to-yaml explicitly.", exception);
            }
            plugin.getLogger().warning("Falling back to YAML storage because storage.fallback-to-yaml is enabled.");
            closeQuietly();
            storage = new YamlStorage(plugin, new File(plugin.getDataFolder(), "data.yml"));
            try {
                storage.init();
            } catch (Exception fallbackFailure) {
                closeQuietly();
                throw new IllegalStateException("YAML fallback also failed", fallbackFailure);
            }
        }
        Map<UUID, Integer> limits = storage.loadLimits();
        if (limits != null) limitCache.putAll(limits);
        else plugin.getLogger().warning("Could not load limit bonuses; using empty cache until the next reload.");
        writer = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "AternumAuction-Storage");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    private void closeQuietly() {
        if (storage != null) {
            try {
                storage.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private Storage create() {
        String type = plugin.getConfig().getString("storage.type", "yaml").toLowerCase(Locale.ENGLISH);
        if ("sqlite".equals(type)) return new SqlStorage(plugin, false);
        if ("mysql".equals(type)) return new SqlStorage(plugin, true);
        return new YamlStorage(plugin, new File(plugin.getDataFolder(), "data.yml"));
    }

    public Storage backend() {
        return storage;
    }

    public boolean healthy() {
        return storage != null && storage.healthy();
    }

    public List<AuctionItem> loadAuctions() {
        return storage.loadAuctions();
    }

    public Map<UUID, List<ItemStack>> loadClaims() {
        return storage.loadClaims();
    }

    public List<Payout> loadPayouts() {
        return storage.loadPayouts();
    }

    public List<Transaction> loadTransactions() {
        return storage.loadTransactions();
    }

    public int limitBonus(UUID player) {
        return limitCache.getOrDefault(player, 0);
    }

    public void loadLimit(UUID player) {
        if (!limitCache.containsKey(player)) {
            int bonus = storage.limitBonus(player);
            if (bonus > 0) limitCache.put(player, bonus);
        }
    }

    public void setLimitBonus(UUID player, int bonus) {
        int safe = Math.max(0, bonus);
        if (safe == 0) limitCache.remove(player);
        else limitCache.put(player, safe);
        submit(new Runnable() {
            @Override public void run() { storage.setLimitBonus(player, safe); }
        });
    }

    /** Synchronous insert. Returns false if the lot could not be persisted. */
    public boolean createAuction(AuctionItem auction) {
        return storage.createAuction(auction);
    }

    /** Synchronous optimistic update. Returns false on a revision conflict. */
    public boolean updateAuction(AuctionItem auction) {
        return storage.updateAuction(auction);
    }

    public void saveAuction(AuctionItem auction) {
        final AuctionItem copy = auction.copy();
        submit(new Runnable() {
            @Override public void run() { storage.saveAuction(copy); }
        });
    }

    public void deleteAuction(UUID id) {
        final UUID target = id;
        submit(new Runnable() {
            @Override public void run() { storage.deleteAuction(target); }
        });
    }

    /**
     * Removes the row synchronously so two servers can never sell the same lot.
     * The revision check prevents a stale server from selling a lot after a
     * newer bid was stored by another server.
     */
    public boolean reserveAuction(UUID id, long revision) {
        return storage.reserveAuction(id, revision);
    }

    public boolean reserveAuction(UUID id) {
        return storage.reserveAuction(id);
    }

    public void saveClaims(UUID owner, List<ItemStack> items) {
        final UUID target = owner;
        final List<ItemStack> copy = items == null ? null : new ArrayList<>(items);
        submit(new Runnable() {
            @Override public void run() { storage.saveClaims(target, copy); }
        });
    }

    public boolean addClaim(UUID owner, ItemStack item) {
        return storage.addClaim(owner, item);
    }

    public List<ItemStack> takeClaims(UUID owner) {
        return storage.takeClaims(owner);
    }

    public void savePayout(Payout payout) {
        storage.savePayout(payout);
    }

    public void deletePayout(Payout payout) {
        storage.deletePayout(payout);
    }

    public List<Payout> takePayouts(UUID owner) {
        return storage.takePayouts(owner);
    }

    public void addTransaction(Transaction transaction) {
        final Transaction copy = transaction;
        submit(new Runnable() {
            @Override public void run() { storage.addTransaction(copy); }
        });
    }

    public void updateAuctionViews(UUID id, int views) {
        final UUID target = id;
        final int value = views;
        submit(new Runnable() {
            @Override public void run() { storage.updateAuctionViews(target, value); }
        });
    }

    public void pruneTransactions(int keep) {
        final int value = keep;
        submit(new Runnable() {
            @Override public void run() { storage.pruneTransactions(value); }
        });
    }

    private void submit(Runnable task) {
        if (writer == null || writer.isShutdown()) {
            try {
                task.run();
            } catch (Throwable throwable) {
                plugin.getLogger().warning("Storage task failed: " + throwable.getMessage());
            }
            return;
        }
        writer.submit(task);
    }

    public void flush() {
        if (writer == null) return;
        try {
            writer.submit(new Runnable() {
                @Override public void run() { }
            }).get(8, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    public void shutdown() {
        if (writer != null) {
            writer.shutdown();
            try {
                writer.awaitTermination(8, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
        closeQuietly();
        storage = null;
    }
}
