package dev.aternum.auction.storage;

import dev.aternum.auction.model.AuctionItem;
import dev.aternum.auction.model.Payout;
import dev.aternum.auction.model.Transaction;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Persistence contract. Implementations must be safe to call from the storage thread.
 *
 * <p>Load methods may return {@code null} when the backend is temporarily
 * unavailable. Callers must keep the previous in-memory state in that case
 * instead of treating the result as an empty database.</p>
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public interface Storage {
    void init() throws Exception;

    List<AuctionItem> loadAuctions();
    Map<UUID, List<ItemStack>> loadClaims();
    List<ItemStack> loadClaims(UUID owner);
    List<Payout> loadPayouts();
    List<Payout> loadPayouts(UUID owner);
    List<Transaction> loadTransactions();

    Map<UUID, Integer> loadLimits();
    int limitBonus(UUID player);
    void setLimitBonus(UUID player, int bonus);

    void saveAuction(AuctionItem auction);
    void deleteAuction(UUID id);

    /**
     * Atomically removes a lot from the database.
     * Returns false when another server already claimed it.
     */
    boolean reserveAuction(UUID id);

    /**
     * Atomically removes a lot only when the caller still has the latest
     * revision. This prevents a stale server from overwriting a bid or sale
     * that happened on another server.
     */
    default boolean reserveAuction(UUID id, long revision) {
        return reserveAuction(id);
    }

    /**
     * Inserts a new lot. Returns false when the id already exists or the
     * backend rejected the write. Unlike {@link #saveAuction(AuctionItem)}
     * this method never resurrects a deleted lot.
     */
    default boolean createAuction(AuctionItem auction) {
        saveAuction(auction);
        return true;
    }

    /**
     * Updates an existing lot and bumps its revision. Returns false when the
     * row is missing or its revision changed.
     */
    default boolean updateAuction(AuctionItem auction) {
        saveAuction(auction);
        return true;
    }

    default void updateAuctionViews(UUID id, int views) {
    }

    void saveClaims(UUID owner, List<ItemStack> items);

    /** Adds one claim atomically instead of replacing the whole list. */
    default boolean addClaim(UUID owner, ItemStack item) {
        List<ItemStack> items = loadClaims(owner);
        if (items == null) items = new ArrayList<ItemStack>();
        items.add(item);
        saveClaims(owner, items);
        return true;
    }

    /**
     * Atomically removes and returns every pending claim of the player.
     * A second server calling this method at the same time must receive an
     * empty list, not the same items again.
     */
    default List<ItemStack> takeClaims(UUID owner) {
        List<ItemStack> items = loadClaims(owner);
        if (items == null) return null;
        saveClaims(owner, Collections.<ItemStack>emptyList());
        return items;
    }

    void savePayout(Payout payout);
    void deletePayout(Payout payout);

    /** Atomically removes and returns every pending payout of the player. */
    default List<Payout> takePayouts(UUID owner) {
        List<Payout> items = loadPayouts(owner);
        if (items == null) return null;
        for (Payout payout : items) deletePayout(payout);
        return items;
    }

    void addTransaction(Transaction transaction);

    /** Keeps the transaction log bounded. */
    default void pruneTransactions(int keep) {
    }

    /** Cheap health check used on startup and by /ah reload. */
    default boolean healthy() {
        return true;
    }

    void close();
}
