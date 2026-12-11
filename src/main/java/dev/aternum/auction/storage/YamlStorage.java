package dev.aternum.auction.storage;

import dev.aternum.auction.AternumAuctionPlugin;
import dev.aternum.auction.model.AuctionItem;
import dev.aternum.auction.model.AuctionType;
import dev.aternum.auction.model.Payout;
import dev.aternum.auction.model.Transaction;
import dev.aternum.auction.model.TransactionType;
import dev.aternum.auction.util.ItemSerializer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * YAML backend. Simple, human readable and dependency free.
 *
 * <p>Writes go to a temporary file first and are moved over the real file,
 * which prevents a crash from leaving a half-written data.yml.</p>
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class YamlStorage implements Storage {
    private final AternumAuctionPlugin plugin;
    private final File file;

    public YamlStorage(AternumAuctionPlugin plugin, File file) {
        this.plugin = plugin;
        this.file = file;
    }

    @Override
    public void init() throws Exception {
        if (!file.exists()) {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            if (!file.createNewFile()) plugin.getLogger().warning("Could not create " + file.getName());
        }
    }

    @Override
    public synchronized List<AuctionItem> loadAuctions() {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<AuctionItem> result = new ArrayList<>();
        ConfigurationSection section = data.getConfigurationSection("auctions");
        if (section == null) return result;
        for (String key : section.getKeys(false)) {
            try {
                String path = "auctions." + key;
                ItemStack item = data.getItemStack(path + ".item");
                if (item == null) continue;
                long now = System.currentTimeMillis();
                result.add(new AuctionItem(
                        UUID.fromString(key),
                        UUID.fromString(data.getString(path + ".seller")),
                        data.getString(path + ".seller-name", "?"),
                        item,
                        AuctionType.from(data.getString(path + ".type", "BIN")),
                        data.getDouble(path + ".price"),
                        data.getDouble(path + ".bid-step", 1),
                        data.getString(path + ".currency", "vault"),
                        data.getString(path + ".category", "misc"),
                        data.getString(path + ".server", ""),
                        data.getLong(path + ".created", now),
                        data.getLong(path + ".expires", now + 3600000L),
                        data.getDouble(path + ".top-bid"),
                        uuid(data.getString(path + ".top-bidder")),
                        data.getString(path + ".top-bidder-name", ""),
                        data.getInt(path + ".views"),
                        data.getLong(path + ".revision", 0)
                ));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    @Override
    public synchronized Map<UUID, List<ItemStack>> loadClaims() {
        YamlConfiguration data = read();
        if (data == null) return null;
        Map<UUID, List<ItemStack>> result = new HashMap<>();
        ConfigurationSection section = data.getConfigurationSection("claims");
        if (section == null) return result;
        for (String key : section.getKeys(false)) {
            try {
                List<ItemStack> items = new ArrayList<>();
                for (Object object : data.getList("claims." + key, Collections.emptyList())) {
                    if (object instanceof ItemStack) items.add((ItemStack) object);
                }
                result.put(UUID.fromString(key), items);
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    @Override
    public synchronized List<ItemStack> loadClaims(UUID owner) {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<ItemStack> result = new ArrayList<>();
        for (Object object : data.getList("claims." + owner, Collections.emptyList())) {
            if (object instanceof ItemStack) result.add((ItemStack) object);
        }
        return result;
    }

    @Override
    public synchronized List<Payout> loadPayouts() {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<Payout> result = new ArrayList<>();
        for (Map<?, ?> map : data.getMapList("payouts")) {
            Payout payout = payout(map);
            if (payout != null) result.add(payout);
        }
        return result;
    }

    @Override
    public synchronized List<Payout> loadPayouts(UUID owner) {
        List<Payout> all = loadPayouts();
        if (all == null) return null;
        List<Payout> result = new ArrayList<>();
        for (Payout payout : all) if (payout.player().equals(owner)) result.add(payout);
        return result;
    }

    @Override
    public synchronized List<Transaction> loadTransactions() {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<Transaction> result = new ArrayList<>();
        for (Map<?, ?> map : data.getMapList("transactions")) {
            try {
                result.add(new Transaction(
                        UUID.fromString(String.valueOf(map.get("id"))),
                        UUID.fromString(String.valueOf(map.get("player"))),
                        String.valueOf(map.get("player-name")),
                        uuid(String.valueOf(map.get("auction-id"))),
                        TransactionType.valueOf(String.valueOf(map.get("type"))),
                        number(map.get("amount")),
                        String.valueOf(map.get("currency")),
                        String.valueOf(map.get("item-name")),
                        String.valueOf(map.get("counterparty")),
                        ((Number) map.get("created")).longValue(),
                        ItemSerializer.decode(String.valueOf(map.get("item")))
                ));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    @Override
    public synchronized Map<UUID, Integer> loadLimits() {
        YamlConfiguration data = read();
        if (data == null) return null;
        Map<UUID, Integer> result = new HashMap<>();
        ConfigurationSection section = data.getConfigurationSection("limits");
        if (section == null) return result;
        for (String key : section.getKeys(false)) {
            try {
                int value = section.getInt(key);
                if (value > 0) result.put(UUID.fromString(key), value);
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    @Override
    public synchronized int limitBonus(UUID player) {
        YamlConfiguration data = read();
        return data == null ? 0 : data.getInt("limits." + player, 0);
    }

    @Override
    public synchronized void setLimitBonus(UUID player, int bonus) {
        YamlConfiguration data = read();
        if (data == null) return;
        data.set("limits." + player, bonus <= 0 ? null : bonus);
        write(data);
    }

    @Override
    public synchronized void saveAuction(AuctionItem auction) {
        YamlConfiguration data = read();
        if (data == null) return;
        writeAuction(data, auction);
        write(data);
    }

    private void writeAuction(YamlConfiguration data, AuctionItem auction) {
        String path = "auctions." + auction.id();
        data.set(path + ".seller", auction.seller().toString());
        data.set(path + ".seller-name", auction.sellerName());
        data.set(path + ".item", auction.item());
        data.set(path + ".type", auction.type().name());
        data.set(path + ".price", auction.price());
        data.set(path + ".bid-step", auction.bidStep());
        data.set(path + ".currency", auction.currency());
        data.set(path + ".category", auction.category());
        data.set(path + ".server", auction.server());
        data.set(path + ".created", auction.createdAt());
        data.set(path + ".expires", auction.expiresAt());
        data.set(path + ".top-bid", auction.topBid());
        data.set(path + ".top-bidder", auction.topBidder() == null ? "" : auction.topBidder().toString());
        data.set(path + ".top-bidder-name", auction.topBidderName());
        data.set(path + ".views", auction.views());
        data.set(path + ".revision", auction.revision());
    }

    @Override
    public synchronized boolean createAuction(AuctionItem auction) {
        YamlConfiguration data = read();
        if (data == null) return false;
        if (data.isConfigurationSection("auctions." + auction.id())) return false;
        auction.markSaved(0);
        writeAuction(data, auction);
        write(data);
        return true;
    }

    @Override
    public synchronized boolean updateAuction(AuctionItem auction) {
        YamlConfiguration data = read();
        if (data == null) return false;
        String path = "auctions." + auction.id();
        if (!data.isConfigurationSection(path)) return false;
        long stored = data.getLong(path + ".revision", 0);
        if (auction.revision() >= 0 && stored != auction.revision()) return false;
        auction.markSaved(stored + 1);
        writeAuction(data, auction);
        write(data);
        return true;
    }

    @Override
    public synchronized void deleteAuction(UUID id) {
        YamlConfiguration data = read();
        if (data == null) return;
        data.set("auctions." + id, null);
        write(data);
    }

    @Override
    public synchronized boolean reserveAuction(UUID id) {
        return reserveAuction(id, -1);
    }

    @Override
    public synchronized boolean reserveAuction(UUID id, long revision) {
        YamlConfiguration data = read();
        if (data == null) return false;
        String path = "auctions." + id;
        if (!data.isConfigurationSection(path)) return false;
        if (revision >= 0 && data.getLong(path + ".revision", 0) != revision) return false;
        data.set(path, null);
        write(data);
        return true;
    }

    @Override
    public synchronized void saveClaims(UUID owner, List<ItemStack> items) {
        YamlConfiguration data = read();
        if (data == null) return;
        if (items == null || items.isEmpty()) data.set("claims." + owner, null);
        else data.set("claims." + owner, items);
        write(data);
    }

    @Override
    public synchronized boolean addClaim(UUID owner, ItemStack item) {
        if (item == null) return true;
        YamlConfiguration data = read();
        if (data == null) return false;
        List<ItemStack> items = new ArrayList<>();
        for (Object object : data.getList("claims." + owner, Collections.emptyList())) {
            if (object instanceof ItemStack) items.add((ItemStack) object);
        }
        items.add(item);
        data.set("claims." + owner, items);
        write(data);
        return true;
    }

    @Override
    public synchronized List<ItemStack> takeClaims(UUID owner) {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<ItemStack> items = new ArrayList<>();
        for (Object object : data.getList("claims." + owner, Collections.emptyList())) {
            if (object instanceof ItemStack) items.add((ItemStack) object);
        }
        data.set("claims." + owner, null);
        write(data);
        return items;
    }

    @Override
    public synchronized void savePayout(Payout payout) {
        YamlConfiguration data = read();
        if (data == null) return;
        List<Map<?, ?>> payouts = new ArrayList<>(data.getMapList("payouts"));
        payouts.add(payoutMap(payout));
        data.set("payouts", payouts);
        write(data);
    }

    private Map<String, Object> payoutMap(Payout payout) {
        Map<String, Object> map = new HashMap<>();
        map.put("player", payout.player().toString());
        map.put("currency", payout.currency());
        map.put("amount", payout.amount());
        map.put("description", payout.description());
        map.put("created", payout.createdAt());
        return map;
    }

    @Override
    public synchronized void deletePayout(Payout payout) {
        YamlConfiguration data = read();
        if (data == null) return;
        List<Map<?, ?>> kept = new ArrayList<>();
        for (Map<?, ?> map : data.getMapList("payouts")) {
            boolean match = String.valueOf(map.get("player")).equalsIgnoreCase(payout.player().toString())
                    && String.valueOf(map.get("currency")).equalsIgnoreCase(String.valueOf(payout.currency()))
                    && number(map.get("amount")) == payout.amount()
                    && number(map.get("created")) == payout.createdAt();
            if (!match) kept.add(map);
        }
        data.set("payouts", new ArrayList<Object>(kept));
        write(data);
    }

    @Override
    public synchronized List<Payout> takePayouts(UUID owner) {
        YamlConfiguration data = read();
        if (data == null) return null;
        List<Payout> taken = new ArrayList<>();
        List<Map<?, ?>> kept = new ArrayList<>();
        for (Map<?, ?> map : data.getMapList("payouts")) {
            Payout payout = payout(map);
            if (payout != null && payout.player().equals(owner)) taken.add(payout);
            else kept.add(map);
        }
        data.set("payouts", new ArrayList<Object>(kept));
        write(data);
        return taken;
    }

    @Override
    public synchronized void addTransaction(Transaction transaction) {
        YamlConfiguration data = read();
        if (data == null) return;
        List<Map<?, ?>> transactions = new ArrayList<>(data.getMapList("transactions"));
        Map<String, Object> map = new HashMap<>();
        map.put("id", transaction.id().toString());
        map.put("player", transaction.player().toString());
        map.put("player-name", transaction.playerName());
        map.put("auction-id", transaction.auctionId() == null ? "" : transaction.auctionId().toString());
        map.put("type", transaction.type().name());
        map.put("amount", transaction.amount());
        map.put("currency", transaction.currency());
        map.put("item-name", transaction.itemName());
        map.put("item", ItemSerializer.encode(transaction.item()));
        map.put("counterparty", transaction.counterparty());
        map.put("created", transaction.createdAt());
        transactions.add(map);
        if (transactions.size() > 5000) {
            transactions = new ArrayList<Map<?, ?>>(transactions.subList(transactions.size() - 5000, transactions.size()));
        }
        data.set("transactions", transactions);
        write(data);
    }

    @Override
    public synchronized void updateAuctionViews(UUID id, int views) {
        YamlConfiguration data = read();
        if (data == null) return;
        String path = "auctions." + id;
        if (!data.isConfigurationSection(path)) return;
        data.set(path + ".views", views);
        write(data);
    }

    @Override
    public synchronized void pruneTransactions(int keep) {
        YamlConfiguration data = read();
        if (data == null) return;
        List<Map<?, ?>> transactions = new ArrayList<>(data.getMapList("transactions"));
        if (transactions.size() <= Math.max(0, keep)) return;
        data.set("transactions", new ArrayList<Object>(transactions.subList(
                Math.max(0, transactions.size() - Math.max(0, keep)), transactions.size())));
        write(data);
    }

    @Override
    public void close() {
    }

    private Payout payout(Map<?, ?> map) {
        try {
            Object created = map.get("created");
            return new Payout(
                    UUID.fromString(String.valueOf(map.get("player"))),
                    String.valueOf(map.get("currency")),
                    number(map.get("amount")),
                    String.valueOf(map.get("description")),
                    created instanceof Number ? ((Number) created).longValue() : 0L
            );
        } catch (Exception exception) {
            return null;
        }
    }

    private YamlConfiguration read() {
        try {
            if (!file.exists()) return new YamlConfiguration();
            return YamlConfiguration.loadConfiguration(file);
        } catch (Exception exception) {
            plugin.getLogger().warning("Could not read " + file.getName() + ": " + exception.getMessage());
            return null;
        }
    }

    private void write(YamlConfiguration data) {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            data.save(temporary);
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicFailure) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not write " + file.getName() + ": " + exception.getMessage());
            if (temporary.exists() && !temporary.delete()) temporary.deleteOnExit();
        }
    }

    private static UUID uuid(String value) {
        try {
            return value == null || value.isEmpty() ? null : UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static double number(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : 0;
    }
}
