package dev.aternum.auction.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.aternum.auction.AternumAuctionPlugin;
import dev.aternum.auction.model.AuctionItem;
import dev.aternum.auction.model.AuctionType;
import dev.aternum.auction.model.Payout;
import dev.aternum.auction.model.Transaction;
import dev.aternum.auction.model.TransactionType;
import dev.aternum.auction.util.ItemSerializer;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SQLite and MySQL backend. Used for shared, multi-server setups.
 *
 * <p>The MySQL backend uses HikariCP, adds the settings required by MySQL 8
 * authentication and keeps every claim/payout operation inside a transaction.
 * </p>
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class SqlStorage implements Storage {
    private final AternumAuctionPlugin plugin;
    private final boolean mysql;
    private final String prefix;
    private final String items;
    private final String claims;
    private final String payouts;
    private final String transactions;
    private final String limits;
    private HikariDataSource dataSource;

    public SqlStorage(AternumAuctionPlugin plugin, boolean mysql) {
        this.plugin = plugin;
        this.mysql = mysql;
        String rawPrefix = plugin.getConfig().getString("storage.mysql.table-prefix", "aternum_");
        if (rawPrefix == null || !rawPrefix.matches("[A-Za-z0-9_]{0,20}")) rawPrefix = "aternum_";
        this.prefix = rawPrefix;
        this.items = prefix + "auction_items";
        this.claims = prefix + "auction_claims";
        this.payouts = prefix + "auction_payouts";
        this.transactions = prefix + "auction_transactions";
        this.limits = prefix + "auction_limits";
        this.dataSource = createPool();
    }

    private HikariDataSource createPool() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("AternumAuction-" + (mysql ? "MySQL" : "SQLite"));
        config.setConnectionTimeout(Math.max(1000, plugin.getConfig().getInt("storage.mysql.connection-timeout-ms", 5000)));
        config.setValidationTimeout(3000);
        config.setMaxLifetime(1800000L);
        if (mysql) {
            String host = plugin.getConfig().getString("storage.mysql.host", "localhost");
            int port = plugin.getConfig().getInt("storage.mysql.port", 3306);
            String database = plugin.getConfig().getString("storage.mysql.database", "aternum_auction");
            String username = plugin.getConfig().getString("storage.mysql.username", "root");
            String password = plugin.getConfig().getString("storage.mysql.password", "");
            boolean ssl = plugin.getConfig().getBoolean("storage.mysql.use-ssl", false);
            boolean allowPublicKey = plugin.getConfig().getBoolean("storage.mysql.allow-public-key-retrieval", true);
            config.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database
                    + "?useSSL=" + ssl
                    + "&allowPublicKeyRetrieval=" + allowPublicKey
                    + "&characterEncoding=UTF-8&serverTimezone=UTC&useUnicode=true"
                    + "&useServerPrepStmts=true&cachePrepStmts=true&rewriteBatchedStatements=true");
            config.setUsername(username);
            config.setPassword(password);
            config.setMaximumPoolSize(Math.max(1, plugin.getConfig().getInt("storage.mysql.pool-size", 8)));
            config.setMinimumIdle(1);
        } else {
            File file = new File(plugin.getDataFolder(), plugin.getConfig().getString("storage.sqlite-file", "data.db"));
            config.setJdbcUrl("jdbc:sqlite:" + file.getAbsolutePath());
            config.setMaximumPoolSize(1);
            config.setMinimumIdle(1);
            config.setConnectionTestQuery("SELECT 1");
        }
        return new HikariDataSource(config);
    }

    @Override
    public void init() throws Exception {
        if (mysql) tryLoad("com.mysql.cj.jdbc.Driver");
        else tryLoad("org.sqlite.JDBC");
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + items + " ("
                    + "id VARCHAR(36) PRIMARY KEY,"
                    + "seller VARCHAR(36) NOT NULL,"
                    + "seller_name VARCHAR(32),"
                    + "item TEXT NOT NULL,"
                    + "type VARCHAR(16),"
                    + "price DOUBLE,"
                    + "bid_step DOUBLE,"
                    + "currency VARCHAR(32),"
                    + "category VARCHAR(32),"
                    + "server VARCHAR(48),"
                    + "created BIGINT,"
                    + "expires BIGINT,"
                    + "top_bid DOUBLE,"
                    + "top_bidder VARCHAR(36),"
                    + "top_bidder_name VARCHAR(32),"
                    + "views INT,"
                    + "revision BIGINT DEFAULT 0"
                    + ")");
            statement.execute("CREATE TABLE IF NOT EXISTS " + claims + " ("
                    + "id " + (mysql ? "BIGINT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT") + ","
                    + "owner VARCHAR(36) NOT NULL,"
                    + "item TEXT NOT NULL,"
                    + "created BIGINT"
                    + ")");
            statement.execute("CREATE TABLE IF NOT EXISTS " + payouts + " ("
                    + "id " + (mysql ? "BIGINT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT") + ","
                    + "player VARCHAR(36) NOT NULL,"
                    + "currency VARCHAR(32),"
                    + "amount DOUBLE,"
                    + "description VARCHAR(160),"
                    + "created BIGINT"
                    + ")");
            statement.execute("CREATE TABLE IF NOT EXISTS " + transactions + " ("
                    + "id VARCHAR(36) PRIMARY KEY,"
                    + "player VARCHAR(36) NOT NULL,"
                    + "player_name VARCHAR(32),"
                    + "auction_id VARCHAR(36),"
                    + "type VARCHAR(24),"
                    + "amount DOUBLE,"
                    + "currency VARCHAR(32),"
                    + "item_name VARCHAR(160),"
                    + "item TEXT,"
                    + "counterparty VARCHAR(32),"
                    + "created BIGINT"
                    + ")");
            try {
                statement.execute("ALTER TABLE " + transactions + " ADD COLUMN item TEXT");
            } catch (SQLException ignored) {
                // Column already exists on upgraded installations.
            }
            try {
                statement.execute("ALTER TABLE " + items + " ADD COLUMN revision BIGINT DEFAULT 0");
            } catch (SQLException ignored) {
                // Column already exists on upgraded installations.
            }
            try {
                if (mysql) statement.execute("ALTER TABLE " + items + " MODIFY COLUMN type VARCHAR(16)");
            } catch (SQLException ignored) {
                // SQLite and already-compatible schemas do not need this migration.
            }
            statement.execute("CREATE TABLE IF NOT EXISTS " + limits + " ("
                    + "player VARCHAR(36) PRIMARY KEY,"
                    + "bonus INT"
                    + ")");
            createIndex(statement, prefix + "idx_claims_owner", claims, "owner");
            createIndex(statement, prefix + "idx_payouts_player", payouts, "player");
            createIndex(statement, prefix + "idx_items_expires", items, "expires");
            createIndex(statement, prefix + "idx_items_server", items, "server");
        }
        if (!healthy()) throw new SQLException("Database health check failed");
    }

    private void createIndex(Statement statement, String name, String table, String column) {
        try {
            statement.execute("CREATE INDEX IF NOT EXISTS " + name + " ON " + table + " (" + column + ")");
        } catch (SQLException ignored) {
        }
    }

    private void tryLoad(String name) {
        try {
            Class.forName(name);
        } catch (Throwable ignored) {
        }
    }

    private Connection connection() throws SQLException {
        return dataSource.getConnection();
    }

    @Override
    public boolean healthy() {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT 1");
             ResultSet rows = statement.executeQuery()) {
            return rows.next();
        } catch (SQLException exception) {
            return false;
        }
    }

    @Override
    public List<AuctionItem> loadAuctions() {
        List<AuctionItem> result = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + items)) {
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    ItemStack item = ItemSerializer.decode(rows.getString("item"));
                    if (item == null) continue;
                    result.add(new AuctionItem(
                            UUID.fromString(rows.getString("id")),
                            UUID.fromString(rows.getString("seller")),
                            rows.getString("seller_name"),
                            item,
                            AuctionType.from(rows.getString("type")),
                            rows.getDouble("price"),
                            rows.getDouble("bid_step"),
                            rows.getString("currency"),
                            rows.getString("category"),
                            rows.getString("server"),
                            rows.getLong("created"),
                            rows.getLong("expires"),
                            rows.getDouble("top_bid"),
                            uuid(rows.getString("top_bidder")),
                            rows.getString("top_bidder_name"),
                            rows.getInt("views"),
                            rows.getLong("revision")
                    ));
                } catch (Exception ignored) {
                }
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load auctions: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public Map<UUID, List<ItemStack>> loadClaims() {
        Map<UUID, List<ItemStack>> result = new HashMap<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT owner, item FROM " + claims + " ORDER BY id ASC")) {
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    UUID owner = UUID.fromString(rows.getString("owner"));
                    ItemStack item = ItemSerializer.decode(rows.getString("item"));
                    if (item != null) result.computeIfAbsent(owner, key -> new ArrayList<ItemStack>()).add(item);
                } catch (Exception ignored) {
                }
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load claims: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public List<ItemStack> loadClaims(UUID owner) {
        List<ItemStack> result = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT item FROM " + claims + " WHERE owner=? ORDER BY id ASC")) {
            statement.setString(1, owner.toString());
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                ItemStack item = ItemSerializer.decode(rows.getString("item"));
                if (item != null) result.add(item);
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load claims: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public List<Payout> loadPayouts() {
        List<Payout> result = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + payouts + " ORDER BY id ASC")) {
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    result.add(new Payout(UUID.fromString(rows.getString("player")), rows.getString("currency"),
                            rows.getDouble("amount"), rows.getString("description"), rows.getLong("created")));
                } catch (Exception ignored) {
                }
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load payouts: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public List<Payout> loadPayouts(UUID owner) {
        List<Payout> result = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + payouts + " WHERE player=? ORDER BY id ASC")) {
            statement.setString(1, owner.toString());
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    result.add(new Payout(owner, rows.getString("currency"), rows.getDouble("amount"),
                            rows.getString("description"), rows.getLong("created")));
                } catch (Exception ignored) {
                }
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load payouts: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public List<Transaction> loadTransactions() {
        List<Transaction> result = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT * FROM " + transactions + " ORDER BY created DESC LIMIT 5000")) {
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    result.add(new Transaction(
                            UUID.fromString(rows.getString("id")),
                            UUID.fromString(rows.getString("player")),
                            rows.getString("player_name"),
                            uuid(rows.getString("auction_id")),
                            TransactionType.valueOf(rows.getString("type")),
                            rows.getDouble("amount"),
                            rows.getString("currency"),
                            rows.getString("item_name"),
                            rows.getString("counterparty"),
                            rows.getLong("created"),
                            ItemSerializer.decode(rows.getString("item"))
                    ));
                } catch (Exception ignored) {
                }
            }
            Collections.reverse(result);
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load transactions: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public Map<UUID, Integer> loadLimits() {
        Map<UUID, Integer> result = new HashMap<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT player, bonus FROM " + limits)) {
            ResultSet rows = statement.executeQuery();
            while (rows.next()) {
                try {
                    int bonus = rows.getInt("bonus");
                    if (bonus > 0) result.put(UUID.fromString(rows.getString("player")), bonus);
                } catch (Exception ignored) {
                }
            }
            return result;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not load limits: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public int limitBonus(UUID player) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT bonus FROM " + limits + " WHERE player=?")) {
            statement.setString(1, player.toString());
            ResultSet rows = statement.executeQuery();
            return rows.next() ? rows.getInt("bonus") : 0;
        } catch (SQLException exception) {
            return 0;
        }
    }

    @Override
    public void setLimitBonus(UUID player, int bonus) {
        try (Connection connection = connection()) {
            if (bonus <= 0) {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + limits + " WHERE player=?")) {
                    delete.setString(1, player.toString());
                    delete.executeUpdate();
                }
                return;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "REPLACE INTO " + limits + " (player, bonus) VALUES (?,?)")) {
                statement.setString(1, player.toString());
                statement.setInt(2, bonus);
                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save limit: " + exception.getMessage());
        }
    }

    @Override
    public void saveAuction(AuctionItem auction) {
        if (exists(auction.id())) updateAuction(auction);
        else createAuction(auction);
    }

    private boolean exists(UUID id) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM " + items + " WHERE id=?")) {
            statement.setString(1, id.toString());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException exception) {
            return false;
        }
    }

    @Override
    public boolean createAuction(AuctionItem auction) {
        String sql = "INSERT INTO " + items + " (id, seller, seller_name, item, type, price, bid_step, currency, category, server, created, expires, top_bid, top_bidder, top_bidder_name, views, revision)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, auction.id().toString());
            bindAuctionFields(statement, auction, 1);
            statement.setLong(17, 0L);
            statement.executeUpdate();
            auction.markSaved(0);
            return true;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not create auction: " + exception.getMessage());
            return false;
        }
    }

    @Override
    public boolean updateAuction(AuctionItem auction) {
        long next = auction.revision() + 1;
        String sql = "UPDATE " + items + " SET seller=?, seller_name=?, item=?, type=?, price=?, bid_step=?, currency=?,"
                + " category=?, server=?, created=?, expires=?, top_bid=?, top_bidder=?, top_bidder_name=?, views=?, revision=?"
                + " WHERE id=? AND revision=?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bindAuctionFields(statement, auction, 0);
            statement.setLong(16, next);
            statement.setString(17, auction.id().toString());
            statement.setLong(18, auction.revision());
            if (statement.executeUpdate() == 0) return false;
            auction.markSaved(next);
            return true;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not update auction: " + exception.getMessage());
            return false;
        }
    }

    private void bindAuctionFields(PreparedStatement statement, AuctionItem auction, int offset) throws SQLException {
        statement.setString(offset + 1, auction.seller().toString());
        statement.setString(offset + 2, auction.sellerName());
        statement.setString(offset + 3, ItemSerializer.encode(auction.item()));
        statement.setString(offset + 4, auction.type().name());
        statement.setDouble(offset + 5, auction.price());
        statement.setDouble(offset + 6, auction.bidStep());
        statement.setString(offset + 7, auction.currency());
        statement.setString(offset + 8, auction.category());
        statement.setString(offset + 9, auction.server());
        statement.setLong(offset + 10, auction.createdAt());
        statement.setLong(offset + 11, auction.expiresAt());
        statement.setDouble(offset + 12, auction.topBid());
        statement.setString(offset + 13, auction.topBidder() == null ? "" : auction.topBidder().toString());
        statement.setString(offset + 14, auction.topBidderName());
        statement.setInt(offset + 15, auction.views());
    }

    @Override
    public void deleteAuction(UUID id) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("DELETE FROM " + items + " WHERE id=?")) {
            statement.setString(1, id.toString());
            statement.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not delete auction: " + exception.getMessage());
        }
    }

    @Override
    public boolean reserveAuction(UUID id) {
        return reserveAuction(id, -1);
    }

    @Override
    public boolean reserveAuction(UUID id, long revision) {
        String sql = revision >= 0 ? "DELETE FROM " + items + " WHERE id=? AND revision=?"
                : "DELETE FROM " + items + " WHERE id=?";
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id.toString());
            if (revision >= 0) statement.setLong(2, revision);
            return statement.executeUpdate() > 0;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not reserve auction: " + exception.getMessage());
            return false;
        }
    }

    @Override
    public void saveClaims(UUID owner, List<ItemStack> items) {
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + claims + " WHERE owner=?")) {
                    delete.setString(1, owner.toString());
                    delete.executeUpdate();
                }
                if (items != null && !items.isEmpty()) {
                    try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + claims + " (owner, item, created) VALUES (?,?,?)")) {
                        for (ItemStack item : items) {
                            insert.setString(1, owner.toString());
                            insert.setString(2, ItemSerializer.encode(item));
                            insert.setLong(3, System.currentTimeMillis());
                            insert.addBatch();
                        }
                        insert.executeBatch();
                    }
                }
                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save claims: " + exception.getMessage());
        }
    }

    @Override
    public boolean addClaim(UUID owner, ItemStack item) {
        if (item == null) return true;
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO " + claims + " (owner, item, created) VALUES (?,?,?)")) {
            statement.setString(1, owner.toString());
            statement.setString(2, ItemSerializer.encode(item));
            statement.setLong(3, System.currentTimeMillis());
            statement.executeUpdate();
            return true;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save claim: " + exception.getMessage());
            return false;
        }
    }

    @Override
    public List<ItemStack> takeClaims(UUID owner) {
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try {
                List<ItemStack> result = new ArrayList<>();
                String select = "SELECT item FROM " + claims + " WHERE owner=?"
                        + (mysql ? " FOR UPDATE" : "");
                try (PreparedStatement statement = connection.prepareStatement(select)) {
                    statement.setString(1, owner.toString());
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            ItemStack item = ItemSerializer.decode(rows.getString("item"));
                            if (item != null) result.add(item);
                        }
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + claims + " WHERE owner=?")) {
                    delete.setString(1, owner.toString());
                    delete.executeUpdate();
                }
                connection.commit();
                return result;
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not take claims: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public void savePayout(Payout payout) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("INSERT INTO " + payouts + " (player, currency, amount, description, created) VALUES (?,?,?,?,?)")) {
            statement.setString(1, payout.player().toString());
            statement.setString(2, payout.currency());
            statement.setDouble(3, payout.amount());
            statement.setString(4, payout.description());
            statement.setLong(5, payout.createdAt());
            statement.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save payout: " + exception.getMessage());
        }
    }

    @Override
    public void deletePayout(Payout payout) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM " + payouts + " WHERE player=? AND currency=? AND amount=? AND created=? AND description=?")) {
            statement.setString(1, payout.player().toString());
            statement.setString(2, payout.currency());
            statement.setDouble(3, payout.amount());
            statement.setLong(4, payout.createdAt());
            statement.setString(5, payout.description());
            statement.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not delete payout: " + exception.getMessage());
        }
    }

    @Override
    public List<Payout> takePayouts(UUID owner) {
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try {
                List<Payout> result = new ArrayList<>();
                String select = "SELECT * FROM " + payouts + " WHERE player=?"
                        + (mysql ? " FOR UPDATE" : "");
                try (PreparedStatement statement = connection.prepareStatement(select)) {
                    statement.setString(1, owner.toString());
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            try {
                                result.add(new Payout(owner, rows.getString("currency"), rows.getDouble("amount"),
                                        rows.getString("description"), rows.getLong("created")));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + payouts + " WHERE player=?")) {
                    delete.setString(1, owner.toString());
                    delete.executeUpdate();
                }
                connection.commit();
                return result;
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not take payouts: " + exception.getMessage());
            return null;
        }
    }

    @Override
    public void addTransaction(Transaction transaction) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO " + transactions + " (id, player, player_name, auction_id, type, amount, currency, item_name, item, counterparty, created) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            statement.setString(1, transaction.id().toString());
            statement.setString(2, transaction.player().toString());
            statement.setString(3, transaction.playerName());
            statement.setString(4, transaction.auctionId() == null ? "" : transaction.auctionId().toString());
            statement.setString(5, transaction.type().name());
            statement.setDouble(6, transaction.amount());
            statement.setString(7, transaction.currency());
            statement.setString(8, transaction.itemName());
            statement.setString(9, ItemSerializer.encode(transaction.item()));
            statement.setString(10, transaction.counterparty());
            statement.setLong(11, transaction.createdAt());
            statement.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save transaction: " + exception.getMessage());
        }
    }

    @Override
    public void updateAuctionViews(UUID id, int views) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + items + " SET views=? WHERE id=?")) {
            statement.setInt(1, views);
            statement.setString(2, id.toString());
            statement.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not update views: " + exception.getMessage());
        }
    }

    @Override
    public void pruneTransactions(int keep) {
        int limit = Math.max(100, keep);
        try (Connection connection = connection()) {
            long threshold = -1;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT created FROM " + transactions + " ORDER BY created DESC LIMIT 1 OFFSET ?")) {
                statement.setInt(1, limit - 1);
                try (ResultSet rows = statement.executeQuery()) {
                    if (rows.next()) threshold = rows.getLong(1);
                }
            }
            if (threshold < 0) return;
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + transactions + " WHERE created < ?")) {
                delete.setLong(1, threshold);
                delete.executeUpdate();
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not prune transactions: " + exception.getMessage());
        }
    }

    @Override
    public void close() {
        if (dataSource != null) dataSource.close();
    }

    private static UUID uuid(String value) {
        try {
            return value == null || value.isEmpty() ? null : UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
