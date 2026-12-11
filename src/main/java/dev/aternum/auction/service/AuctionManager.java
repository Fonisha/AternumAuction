package dev.aternum.auction.service;

import dev.aternum.auction.AternumAuctionPlugin;
import dev.aternum.auction.api.event.AuctionBidEvent;
import dev.aternum.auction.api.event.AuctionClaimEvent;
import dev.aternum.auction.api.event.AuctionExpireEvent;
import dev.aternum.auction.api.event.AuctionPostPurchaseEvent;
import dev.aternum.auction.api.event.AuctionPostRequestEvent;
import dev.aternum.auction.api.event.AuctionPostSellEvent;
import dev.aternum.auction.api.event.AuctionPrePurchaseEvent;
import dev.aternum.auction.api.event.AuctionPreSellEvent;
import dev.aternum.auction.api.event.AuctionRemoveEvent;
import dev.aternum.auction.api.event.AuctionRequestFulfilledEvent;
import dev.aternum.auction.config.BlacklistManager;
import dev.aternum.auction.config.CategoryManager;
import dev.aternum.auction.config.ConfigManager;
import dev.aternum.auction.config.Messages;
import dev.aternum.auction.economy.CurrencyRegistry;
import dev.aternum.auction.model.AuctionItem;
import dev.aternum.auction.model.AuctionSort;
import dev.aternum.auction.model.AuctionType;
import dev.aternum.auction.model.Payout;
import dev.aternum.auction.model.Transaction;
import dev.aternum.auction.model.TransactionType;
import dev.aternum.auction.script.ScriptContext;
import dev.aternum.auction.script.ScriptManager;
import dev.aternum.auction.storage.StorageManager;
import dev.aternum.auction.util.ItemSignature;
import dev.aternum.auction.util.Scheduler;
import dev.aternum.auction.util.SoundUtil;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Core auction logic: listing, buying, bidding, expiry, claims and history.
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class AuctionManager implements Listener {
    private final AternumAuctionPlugin plugin;
    private final ConfigManager config;
    private final Messages messages;
    private final CategoryManager categories;
    private final BlacklistManager blacklist;
    private final CurrencyRegistry currencies;
    private final StorageManager storage;
    private final DiscordService discord;
    private final ScriptManager scripts;

    private final Map<UUID, AuctionItem> auctions = new ConcurrentHashMap<>();
    private final Map<UUID, List<ItemStack>> claims = new ConcurrentHashMap<>();
    private final Map<UUID, List<Payout>> payouts = new ConcurrentHashMap<>();
    private final Map<UUID, List<Transaction>> history = new ConcurrentHashMap<>();
    private final Set<UUID> dirtyViews = Collections.newSetFromMap(new ConcurrentHashMap<UUID, Boolean>());
    private final Map<UUID, Long> localWrites = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private Scheduler.Task expireTask;

    public AuctionManager(AternumAuctionPlugin plugin, ConfigManager config, Messages messages,
                          CategoryManager categories, BlacklistManager blacklist, CurrencyRegistry currencies,
                          StorageManager storage, DiscordService discord) {
        this.plugin = plugin;
        this.config = config;
        this.messages = messages;
        this.categories = categories;
        this.blacklist = blacklist;
        this.currencies = currencies;
        this.storage = storage;
        this.discord = discord;
        this.scripts = plugin.getScriptManager();
    }

    public void load() {
        List<AuctionItem> loadedAuctions = storage.loadAuctions();
        if (loadedAuctions == null) {
            plugin.getLogger().severe("Could not load auctions. Keeping the current in-memory state to avoid data loss.");
            startExpiryTask();
            return;
        }
        Map<UUID, List<ItemStack>> loadedClaims = storage.loadClaims();
        List<Payout> loadedPayouts = storage.loadPayouts();
        List<Transaction> loadedHistory = storage.loadTransactions();

        auctions.clear();
        localWrites.clear();
        for (AuctionItem auction : loadedAuctions) auctions.put(auction.id(), auction);

        if (loadedClaims != null) {
            claims.clear();
            for (Map.Entry<UUID, List<ItemStack>> entry : loadedClaims.entrySet()) {
                claims.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        } else {
            plugin.getLogger().warning("Could not load claims. Keeping the current in-memory claims.");
        }

        if (loadedPayouts != null) {
            payouts.clear();
            for (Payout payout : loadedPayouts) {
                payouts.computeIfAbsent(payout.player(), key -> new ArrayList<Payout>()).add(payout);
            }
        } else {
            plugin.getLogger().warning("Could not load payouts. Keeping the current in-memory payouts.");
        }

        if (loadedHistory != null) {
            history.clear();
            for (Transaction transaction : loadedHistory) {
                List<Transaction> list = history.computeIfAbsent(transaction.player(), key -> new ArrayList<Transaction>());
                list.add(transaction);
                if (list.size() > config.integer("settings.history-limit", 500)) list.remove(0);
            }
        } else {
            plugin.getLogger().warning("Could not load history. Keeping the current in-memory history.");
        }
        int retention = config.integer("settings.history-retention", 5000);
        if (retention > 0) storage.pruneTransactions(retention);
        startExpiryTask();
    }

    public void reload() {
        if (expireTask != null) expireTask.cancel();
        flushViews();
        storage.flush();
        load();
    }

    public void shutdown() {
        if (expireTask != null) expireTask.cancel();
        expireTask = null;
        flushViews();
    }

    private void startExpiryTask() {
        if (expireTask != null) expireTask.cancel();
        expireTask = Scheduler.runTimer(plugin, new Runnable() {
            @Override
            public void run() {
                expire();
                flushViews();
            }
        }, 20L * 30, 20L * 30);
    }

    public AuctionResult list(Player seller, ItemStack hand, double price, int amount, AuctionType type,
                              String currency, int hours) {
        if (hand == null || hand.getType() == Material.AIR) return AuctionResult.fail("no-item");
        if (type == null) type = AuctionType.BIN;
        if (type == AuctionType.BIN && !config.bool("settings.allow-bin", true)) return AuctionResult.fail("disabled");
        if (type == AuctionType.BID && !config.bool("settings.allow-bidding", true)) return AuctionResult.fail("disabled");
        if (!hasPermission(seller, type)) return AuctionResult.fail("no-permission");

        double min = config.decimal("settings.min-price", 1);
        double max = config.decimal("settings.max-price", 1000000000);
        if (!validPrice(price, min, max)) {
            return AuctionResult.fail("invalid-price", values("min", format(currency, min), "max", format(currency, max)));
        }
        if (amount < 1 || amount > hand.getAmount()) return AuctionResult.fail("invalid-amount");
        if (!currencies.available(currency)) return AuctionResult.fail("no-economy", values("currency", currency));
        dev.aternum.auction.economy.Currency selected = currencies.get(currency);
        if (selected != null && selected.permission() != null && !selected.permission().isEmpty()
                && !seller.hasPermission(selected.permission())) return AuctionResult.fail("no-permission");
        if (seller.getGameMode() == GameMode.CREATIVE && !config.bool("settings.allow-creative", false)
                && !seller.hasPermission("aternumauction.bypass.creative")) return AuctionResult.fail("no-permission");

        String blocked = blacklist.check(seller, hand);
        if (blocked != null) return AuctionResult.fail(blocked);

        int active = count(seller.getUniqueId());
        int limit = config.limit(seller, storage.limitBonus(seller.getUniqueId()));
        if (active >= limit) return AuctionResult.fail("listing-limit", values("limit", String.valueOf(limit)));

        ItemStack listed = hand.clone();
        listed.setAmount(amount);

        if (config.bool("settings.prevent-duplicate-signatures", false)
                && duplicateListing(seller.getUniqueId(), listed)) {
            return AuctionResult.fail("duplicate-item");
        }

        AuctionPreSellEvent pre = new AuctionPreSellEvent(seller, listed, amount, price, type, currency);
        Bukkit.getPluginManager().callEvent(pre);
        if (pre.isCancelled()) return AuctionResult.fail("cancelled");
        price = pre.getPrice();
        if (!validPrice(price, min, max)) {
            return AuctionResult.fail("invalid-price", values("min", format(currency, min), "max", format(currency, max)));
        }

        ScriptContext listContext = scripts.context(null, seller, price);
        listContext.item(listed);
        listContext.put("total", price);
        listContext.put("amount", amount);
        listContext.put("unit_price", amount <= 0 ? price : price / amount);
        listContext.put("type", type.name());
        listContext.put("currency", currency);
        listContext.put("category", categories.resolve(listed));
        listContext.put("seller", seller.getName());
        listContext.put("seller_uuid", seller.getUniqueId());
        ScriptManager.Outcome listScripts = scripts.run(ScriptManager.LIST, listContext);
        if (listScripts.denied) {
            if (listScripts.reason != null) messages.sendRaw(seller, listScripts.reason);
            return AuctionResult.fail("cancelled");
        }

        long now = System.currentTimeMillis();
        if (type == AuctionType.BUY_REQUEST) {
            if (!currencies.has(currency, seller, price) || !currencies.withdraw(currency, seller, price)) {
                return AuctionResult.fail("not-enough");
            }
            AuctionItem request = new AuctionItem(UUID.randomUUID(), seller.getUniqueId(), seller.getName(), listed,
                    AuctionType.BUY_REQUEST, price, 0, currency, categories.resolve(listed), config.serverId(), now,
                    now + config.durationMillis(hours), 0, null, "", 0);
            if (!persistCreate(request)) {
                refund(seller.getUniqueId(), currency, price, "payout.request-refund", request.displayName());
                return AuctionResult.fail("storage-error");
            }
            auctions.put(request.id(), request);
            record(seller.getUniqueId(), seller.getName(), request, TransactionType.LISTING, 0, currency,
                    request.displayName(), "");
            Bukkit.getPluginManager().callEvent(new AuctionPostRequestEvent(seller, request));
            Map<String, String> placeholders = placeholders(request);
            placeholders.put("player", seller.getName());
            announceListing(request, placeholders);
            discord.send("listing", messages.get("discord.request-created", placeholders),
                    seller.getName() + " — " + request.displayName() + " — " + format(currency, price));
            return AuctionResult.ok("buy-request-listed", placeholders, request);
        }

        AuctionItem auction = new AuctionItem(
                UUID.randomUUID(), seller.getUniqueId(), seller.getName(), listed, type, price,
                Math.max(0.01, config.decimal("settings.bid-step", 1)), currency, categories.resolve(listed),
                config.serverId(), now, now + config.durationMillis(hours), 0, null, "", 0
        );
        ItemStack original = hand.clone();
        removeFromHand(seller, amount);
        if (!persistCreate(auction)) {
            restore(seller, original);
            return AuctionResult.fail("storage-error");
        }
        auctions.put(auction.id(), auction);
        record(seller.getUniqueId(), seller.getName(), auction, TransactionType.LISTING, 0, currency,
                auction.displayName(), "");
        Bukkit.getPluginManager().callEvent(new AuctionPostSellEvent(seller, auction));
        SoundUtil.play(plugin, seller, "success");

        Map<String, String> placeholders = placeholders(auction);
        placeholders.put("player", seller.getName());
        announceListing(auction, placeholders);
        discord.send("listing", messages.get("discord.listing", placeholders),
                seller.getName() + " — " + auction.displayName() + " — " + format(currency, price));
        return AuctionResult.ok(type == AuctionType.BID ? "listed-bid" : "listed", placeholders, auction);
    }

    private boolean hasPermission(Player player, AuctionType type) {
        if (type == AuctionType.BUY_REQUEST) return player.hasPermission("aternumauction.buy");
        if (type == AuctionType.BID) return player.hasPermission("aternumauction.bid");
        return player.hasPermission("aternumauction.sell");
    }

    private boolean validPrice(double price, double min, double max) {
        return Double.isFinite(price) && price >= min && price <= max;
    }

    /** Fulfils a buy request with the item in the seller's hand. */
    public AuctionResult fulfilRequest(Player seller, UUID id, int amount) {
        lock.lock();
        try {
            AuctionItem request = auctions.get(id);
            if (request == null || request.type() != AuctionType.BUY_REQUEST || !request.isActive()) {
                return AuctionResult.fail("not-found");
            }
            if (!seller.hasPermission("aternumauction.sell")) return AuctionResult.fail("no-permission");
            if (request.seller().equals(seller.getUniqueId())) return AuctionResult.fail("own-lot");
            if (seller.getGameMode() == GameMode.CREATIVE && !config.bool("settings.allow-creative", false)
                    && !seller.hasPermission("aternumauction.bypass.creative")) return AuctionResult.fail("no-permission");
            ItemStack hand = seller.getInventory().getItemInMainHand();
            ItemStack requested = request.item();
            if (hand == null || hand.getType() == Material.AIR || requested == null
                    || !sameItemIgnoringAmount(hand, requested)) {
                return AuctionResult.fail("request-item-mismatch");
            }
            String blocked = blacklist.check(seller, hand);
            if (blocked != null) return AuctionResult.fail(blocked);
            if (!currencies.available(request.currency())) {
                return AuctionResult.fail("no-economy", values("currency", request.currency()));
            }
            dev.aternum.auction.economy.Currency selectedCurrency = currencies.get(request.currency());
            if (selectedCurrency != null && selectedCurrency.permission() != null
                    && !selectedCurrency.permission().isEmpty()
                    && !seller.hasPermission(selectedCurrency.permission())) return AuctionResult.fail("no-permission");
            int deliver = Math.min(Math.max(1, amount), Math.min(hand.getAmount(), requested.getAmount()));
            double unit = request.price() / Math.max(1, requested.getAmount());
            double payout = unit * deliver;
            if (!validPrice(payout, 0, config.decimal("settings.max-price", 1000000000))) {
                return AuctionResult.fail("invalid-price");
            }

            ScriptContext requestContext = scripts.context(request, seller, payout);
            requestContext.put("seller", seller.getName());
            requestContext.put("seller_uuid", seller.getUniqueId());
            requestContext.put("buyer", Bukkit.getOfflinePlayer(request.seller()));
            requestContext.put("amount", deliver);
            requestContext.put("total", payout);
            requestContext.put("unit_price", deliver <= 0 ? payout : payout / deliver);
            ScriptManager.Outcome requestScripts = scripts.run(ScriptManager.REQUEST, requestContext);
            if (requestScripts.denied) {
                if (requestScripts.reason != null) messages.sendRaw(seller, requestScripts.reason);
                return AuctionResult.fail("cancelled");
            }

            if (!storage.reserveAuction(id, request.revision())) {
                auctions.remove(id);
                return AuctionResult.fail("not-active");
            }
            auctions.remove(id);

            removeFromHand(seller, deliver);

            double requestCommission = Math.min(Math.max(0, requestScripts.commission), payout);
            depositOrQueue(seller.getUniqueId(), request.currency(), payout - requestCommission,
                    messages.get("payout.request-sale", values("item", request.displayName())));
            if (requestCommission > 0) {
                depositCommission(request.currency(), requestCommission,
                        messages.get("payout.commission", values("item", request.displayName())));
            }
            record(seller.getUniqueId(), seller.getName(), request, TransactionType.REQUEST_FULFILL,
                    payout - requestCommission, request.currency(), request.displayName(), request.sellerName());
            record(request.seller(), request.sellerName(), request, TransactionType.PURCHASE, payout,
                    request.currency(), request.displayName(), seller.getName());

            if (deliver < requested.getAmount()) {
                ItemStack remaining = requested.clone();
                remaining.setAmount(remaining.getAmount() - deliver);
                AuctionItem remainder = new AuctionItem(UUID.randomUUID(), request.seller(), request.sellerName(),
                        remaining, AuctionType.BUY_REQUEST, request.price() - payout, 0, request.currency(),
                        request.category(), request.server(), request.createdAt(), request.expiresAt(), 0, null,
                        "", request.views());
                if (persistCreate(remainder)) {
                    auctions.put(remainder.id(), remainder);
                } else {
                    refund(request.seller(), request.currency(), request.price() - payout,
                            "payout.request-remainder", request.displayName());
                }
            }

            Bukkit.getPluginManager().callEvent(new AuctionPostSellEvent(seller, request));
            Bukkit.getPluginManager().callEvent(new AuctionRequestFulfilledEvent(seller, request, payout));
            Player requester = Bukkit.getPlayer(request.seller());
            if (requester != null) {
                Bukkit.getPluginManager().callEvent(new AuctionPostPurchaseEvent(requester, request, payout));
            }
            SoundUtil.play(plugin, seller, "success");
            discord.send("purchase", messages.get("discord.request-fulfilled", values("player", seller.getName())),
                    seller.getName() + " — " + request.displayName() + " — " + format(request.currency(), payout));
            return AuctionResult.ok("buy-request-fulfilled", values("item", request.displayName(),
                    "price", format(request.currency(), payout)), request);
        } finally {
            lock.unlock();
        }
    }

    public AuctionResult buy(Player buyer, UUID id) {
        lock.lock();
        try {
            AuctionItem auction = auctions.get(id);
            if (auction == null || !visible(auction)) return AuctionResult.fail("not-found");
            if (!auction.isActive()) return AuctionResult.fail("not-active");
            if (auction.type() == AuctionType.BID || auction.type() == AuctionType.BUY_REQUEST) {
                return AuctionResult.fail("not-active");
            }
            if (!config.bool("settings.allow-bin", true)) return AuctionResult.fail("disabled");
            if (!buyer.hasPermission("aternumauction.buy")) return AuctionResult.fail("no-permission");
            if (config.bool("settings.prevent-own-purchase", true) && auction.seller().equals(buyer.getUniqueId())) {
                return AuctionResult.fail("own-lot");
            }
            String currency = auction.currency();
            if (!currencies.available(currency)) return AuctionResult.fail("no-economy", values("currency", currency));
            dev.aternum.auction.economy.Currency selectedCurrency = currencies.get(currency);
            if (selectedCurrency != null && selectedCurrency.permission() != null
                    && !selectedCurrency.permission().isEmpty()
                    && !buyer.hasPermission(selectedCurrency.permission())) return AuctionResult.fail("no-permission");

            double price = auction.price();
            AuctionPrePurchaseEvent event = new AuctionPrePurchaseEvent(buyer, auction, price);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled()) return AuctionResult.fail("cancelled");
            price = event.getPrice();
            double min = config.decimal("settings.min-price", 1);
            double max = config.decimal("settings.max-price", 1000000000);
            if (!validPrice(price, min, max)) {
                return AuctionResult.fail("invalid-price", values("min", format(currency, min), "max", format(currency, max)));
            }

            if (!currencies.has(currency, buyer, price)) return AuctionResult.fail("not-enough");
            if (!hasSpace(buyer, auction.item())) return AuctionResult.fail("inventory-full");

            ScriptManager.Outcome purchaseScripts = scripts.run(ScriptManager.PURCHASE,
                    scripts.context(auction, buyer, price));
            if (purchaseScripts.denied) {
                if (purchaseScripts.reason != null) messages.sendRaw(buyer, purchaseScripts.reason);
                return AuctionResult.fail("cancelled");
            }

            if (!currencies.withdraw(currency, buyer, price)) return AuctionResult.fail("not-enough");

            if (!storage.reserveAuction(id, auction.revision())) {
                refund(buyer.getUniqueId(), currency, price, "payout.purchase-refund", auction.displayName());
                auctions.remove(id);
                return AuctionResult.fail("not-active");
            }
            auctions.remove(id);

            Map<Integer, ItemStack> left = buyer.getInventory().addItem(auction.item());
            for (ItemStack item : left.values()) addClaim(buyer.getUniqueId(), item);

            double tax = tax(price);
            double commission = Math.min(Math.max(0, purchaseScripts.commission), Math.max(0, price - tax));
            depositOrQueue(auction.seller(), currency, price - tax - commission,
                    messages.get("payout.sale", values("item", auction.displayName())));
            if (commission > 0) {
                depositCommission(currency, commission,
                        messages.get("payout.commission", values("item", auction.displayName())));
            }
            record(buyer.getUniqueId(), buyer.getName(), auction, TransactionType.PURCHASE, price, currency,
                    auction.displayName(), auction.sellerName());
            record(auction.seller(), auction.sellerName(), auction, TransactionType.SALE, price - tax - commission,
                    currency, auction.displayName(), buyer.getName());

            Bukkit.getPluginManager().callEvent(new AuctionPostPurchaseEvent(buyer, auction, price));
            SoundUtil.play(plugin, buyer, "success");

            Map<String, String> placeholders = placeholders(auction);
            placeholders.put("player", buyer.getName());
            placeholders.put("buyer", buyer.getName());
            announcePurchase(auction, placeholders);
            discord.send("purchase", messages.get("discord.purchase", placeholders),
                    buyer.getName() + " — " + auction.displayName() + " — " + format(currency, price));
            return AuctionResult.ok("bought", placeholders, auction);
        } finally {
            lock.unlock();
        }
    }

    public AuctionResult bid(Player bidder, UUID id) {
        return bid(bidder, id, -1);
    }

    /**
     * Places a bid. When {@code expectedPrice} is non-negative the bid is
     * rejected if the price changed after the confirmation screen was opened.
     */
    public AuctionResult bid(Player bidder, UUID id, double expectedPrice) {
        lock.lock();
        try {
            AuctionItem auction = auctions.get(id);
            if (auction == null || !visible(auction)) return AuctionResult.fail("not-found");
            if (!auction.isActive()) return AuctionResult.fail("not-active");
            if (auction.type() != AuctionType.BID) return AuctionResult.fail("not-active");
            if (!config.bool("settings.allow-bidding", true)) return AuctionResult.fail("disabled");
            if (!bidder.hasPermission("aternumauction.bid")) return AuctionResult.fail("no-permission");
            if (auction.seller().equals(bidder.getUniqueId())) return AuctionResult.fail("bid-own");
            String currency = auction.currency();
            double amount = auction.currentPrice();
            if (!Double.isFinite(amount) || amount <= 0) return AuctionResult.fail("invalid-price");
            if (expectedPrice >= 0 && Math.abs(expectedPrice - amount) > 0.001) {
                return AuctionResult.fail("price-changed", values("price", format(currency, amount)));
            }
            if (bidder.getUniqueId().equals(auction.topBidder())) {
                return AuctionResult.fail("bid-too-low", values("price", format(currency, amount)));
            }
            double min = config.decimal("settings.min-price", 1);
            double max = config.decimal("settings.max-price", 1000000000);
            if (!validPrice(amount, min, max)) {
                return AuctionResult.fail("invalid-price", values("min", format(currency, min), "max", format(currency, max)));
            }
            if (!currencies.available(currency)) return AuctionResult.fail("no-economy", values("currency", currency));
            dev.aternum.auction.economy.Currency selectedCurrency = currencies.get(currency);
            if (selectedCurrency != null && selectedCurrency.permission() != null
                    && !selectedCurrency.permission().isEmpty()
                    && !bidder.hasPermission(selectedCurrency.permission())) return AuctionResult.fail("no-permission");

            AuctionBidEvent event = new AuctionBidEvent(bidder, auction, amount);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled()) return AuctionResult.fail("cancelled");

            if (!currencies.has(currency, bidder, amount)) return AuctionResult.fail("not-enough");

            ScriptManager.Outcome bidScripts = scripts.run(ScriptManager.BID, scripts.context(auction, bidder, amount));
            if (bidScripts.denied) {
                if (bidScripts.reason != null) messages.sendRaw(bidder, bidScripts.reason);
                return AuctionResult.fail("cancelled");
            }

            if (!currencies.withdraw(currency, bidder, amount)) return AuctionResult.fail("not-enough");

            UUID previousBidder = auction.topBidder();
            String previousName = auction.topBidderName();
            double previousBid = auction.topBid();
            long previousExpiry = auction.expiresAt();
            auction.placeBid(bidder.getUniqueId(), bidder.getName(), amount);
            int antiSnipe = Math.max(0, config.integer("settings.anti-snipe-seconds", 0));
            if (antiSnipe > 0) {
                long remaining = auction.expiresAt() - System.currentTimeMillis();
                if (remaining <= antiSnipe * 1000L) {
                    auction.extendExpiry(antiSnipe * 1000L - Math.max(0, remaining) + 1000L);
                }
            }
            if (!persistUpdate(auction)) {
                auction.placeBid(previousBidder, previousName, previousBid);
                auction.setExpiry(previousExpiry);
                refund(bidder.getUniqueId(), currency, amount, "payout.bid-refund", auction.displayName());
                return AuctionResult.fail("price-changed", values("price", format(currency, auction.currentPrice())));
            }

            if (previousBidder != null) {
                depositOrQueue(previousBidder, currency, previousBid,
                        messages.get("payout.outbid", values("item", auction.displayName())));
                record(previousBidder, previousName, auction, TransactionType.REFUND, previousBid,
                        currency, auction.displayName(), bidder.getName());
            }
            record(bidder.getUniqueId(), bidder.getName(), auction, TransactionType.BID, amount, currency,
                    auction.displayName(), auction.sellerName());
            SoundUtil.play(plugin, bidder, "success");
            discord.send("bid", messages.get("discord.bid", values("player", bidder.getName())),
                    bidder.getName() + " — " + auction.displayName() + " — " + format(currency, amount));
            return AuctionResult.ok("bid-placed", values("price", format(currency, amount)), auction);
        } finally {
            lock.unlock();
        }
    }

    public AuctionResult remove(Player actor, UUID id, boolean admin) {
        return removeInternal(id, actor, actor == null ? "CONSOLE" : actor.getName(), admin);
    }

    public AuctionResult removeByConsole(UUID id) {
        return removeInternal(id, null, "CONSOLE", true);
    }

    private AuctionResult removeInternal(UUID id, Player actor, String actorName, boolean admin) {
        lock.lock();
        try {
            AuctionItem auction = auctions.get(id);
            if (auction == null) return AuctionResult.fail("not-found");
            if (!admin && (actor == null || !auction.seller().equals(actor.getUniqueId()))) {
                return AuctionResult.fail("no-permission");
            }
            ScriptManager.Outcome removeScripts = scripts.run(ScriptManager.REMOVE,
                    scripts.context(auction, actor, auction.currentPrice()));
            if (removeScripts.denied) {
                if (removeScripts.reason != null && actor != null) messages.sendRaw(actor, removeScripts.reason);
                return AuctionResult.fail("no-permission");
            }
            if (!storage.reserveAuction(id, auction.revision())) {
                auctions.remove(id);
                return AuctionResult.fail("not-found");
            }
            auctions.remove(id);

            if (auction.type() == AuctionType.BUY_REQUEST) {
                depositOrQueue(auction.seller(), auction.currency(), auction.price(),
                        messages.get("payout.request-cancelled", values("item", auction.displayName())));
                record(auction.seller(), auction.sellerName(), auction, TransactionType.REFUND,
                        auction.price(), auction.currency(), auction.displayName(), actorName);
            } else if (auction.type() == AuctionType.BID && auction.topBidder() != null) {
                depositOrQueue(auction.topBidder(), auction.currency(), auction.topBid(),
                        messages.get("payout.lot-removed", values("item", auction.displayName())));
                record(auction.topBidder(), auction.topBidderName(), auction, TransactionType.REFUND,
                        auction.topBid(), auction.currency(), auction.displayName(), actorName);
            }
            if (auction.type() != AuctionType.BUY_REQUEST) {
                restore(auction.seller(), auction.item());
            }
            record(auction.seller(), auction.sellerName(), auction,
                    admin ? TransactionType.ADMIN_REMOVE : TransactionType.REMOVE, 0,
                    auction.currency(), auction.displayName(), actorName);
            Bukkit.getPluginManager().callEvent(new AuctionRemoveEvent(actor, auction, admin));
            discord.send("admin", messages.get(admin ? "discord.admin-removed" : "discord.removed",
                            values("player", actorName)),
                    auction.sellerName() + " — " + auction.displayName());
            return AuctionResult.ok(admin ? "admin-removed" : "removed", placeholders(auction), auction);
        } finally {
            lock.unlock();
        }
    }

    public void claim(Player player) {
        lock.lock();
        try {
            List<ItemStack> takenItems = storage.takeClaims(player.getUniqueId());
            if (takenItems == null) {
                messages.send(player, "storage-error");
                return;
            }
            List<Payout> takenPayouts = storage.takePayouts(player.getUniqueId());
            boolean payoutReadFailed = takenPayouts == null;
            if (payoutReadFailed) {
                takenPayouts = Collections.emptyList();
                plugin.getLogger().warning("Could not read payouts for " + player.getName()
                        + "; they remain in the database and will be retried.");
            }
            claims.remove(player.getUniqueId());
            if (!payoutReadFailed) payouts.remove(player.getUniqueId());

            int itemCount = 0;
            List<ItemStack> remaining = new ArrayList<>();
            for (ItemStack item : takenItems) {
                Map<Integer, ItemStack> left = player.getInventory().addItem(item);
                if (left.isEmpty()) itemCount++;
                else remaining.addAll(left.values());
            }
            if (!remaining.isEmpty()) {
                for (ItemStack item : remaining) addClaim(player.getUniqueId(), item);
                claims.put(player.getUniqueId(), new ArrayList<>(remaining));
            }

            int paid = 0;
            List<Payout> unpaid = new ArrayList<>();
            for (Payout payout : takenPayouts) {
                if (currencies.deposit(payout.currency(), player, payout.amount())) {
                    paid++;
                    record(player.getUniqueId(), player.getName(), null, TransactionType.CLAIM,
                            payout.amount(), payout.currency(), payout.description(), "");
                } else {
                    unpaid.add(payout);
                    storage.savePayout(payout);
                }
            }
            if (!unpaid.isEmpty()) payouts.put(player.getUniqueId(), unpaid);

            Bukkit.getPluginManager().callEvent(new AuctionClaimEvent(player, takenItems, takenPayouts));
            if (payoutReadFailed) messages.send(player, "storage-error");
            if (itemCount == 0 && paid == 0) {
                if (!payoutReadFailed) messages.send(player, "nothing-to-claim");
            } else {
                if (itemCount > 0) messages.send(player, "claimed-items", values("amount", String.valueOf(itemCount)));
                if (paid > 0) messages.send(player, "claimed-money", values("amount", String.valueOf(paid)));
            }
        } finally {
            lock.unlock();
        }
    }

    private void expire() {
        lock.lock();
        try {
            for (AuctionItem auction : new ArrayList<>(auctions.values())) {
                if (!auction.isExpired()) continue;
                if (config.multiServer() && !auction.server().isEmpty()
                        && !auction.server().equalsIgnoreCase(config.serverId())) continue;

                Player winner = auction.type() == AuctionType.BID && auction.topBidder() != null
                        ? Bukkit.getPlayer(auction.topBidder()) : null;
                Player actor = winner != null ? winner : Bukkit.getPlayer(auction.seller());
                ScriptContext expireContext = scripts.context(auction, actor, auction.currentPrice());
                if (winner != null) expireContext.put("buyer", Bukkit.getOfflinePlayer(winner.getUniqueId()));
                ScriptManager.Outcome expireScripts = scripts.run(ScriptManager.EXPIRE, expireContext);
                if (expireScripts.denied) continue;

                if (!storage.reserveAuction(auction.id(), auction.revision())) {
                    auctions.remove(auction.id());
                    continue;
                }
                auctions.remove(auction.id());

                if (auction.type() == AuctionType.BUY_REQUEST) {
                    depositOrQueue(auction.seller(), auction.currency(), auction.price(),
                            messages.get("payout.request-expired", values("item", auction.displayName())));
                    record(auction.seller(), auction.sellerName(), auction, TransactionType.REFUND,
                            auction.price(), auction.currency(), auction.displayName(), "");
                } else if (auction.type() == AuctionType.BID && auction.topBidder() != null) {
                    deliver(auction.topBidder(), auction.item());
                    double tax = tax(auction.topBid());
                    double expireCommission = Math.min(Math.max(0, expireScripts.commission),
                            Math.max(0, auction.topBid() - tax));
                    depositOrQueue(auction.seller(), auction.currency(),
                            auction.topBid() - tax - expireCommission,
                            messages.get("payout.auction-end", values("item", auction.displayName())));
                    if (expireCommission > 0) {
                        depositCommission(auction.currency(), expireCommission,
                                messages.get("payout.commission", values("item", auction.displayName())));
                    }
                    record(auction.seller(), auction.sellerName(), auction, TransactionType.SALE,
                            auction.topBid() - tax - expireCommission, auction.currency(),
                            auction.displayName(), auction.topBidderName());
                    record(auction.topBidder(), auction.topBidderName(), auction, TransactionType.PURCHASE,
                            auction.topBid(), auction.currency(), auction.displayName(), auction.sellerName());
                    if (winner != null) {
                        messages.send(winner, "won",
                                values("item", auction.displayName(), "price", format(auction.currency(), auction.topBid())));
                        Bukkit.getPluginManager().callEvent(new AuctionPostPurchaseEvent(winner, auction, auction.topBid()));
                    }
                } else {
                    restore(auction.seller(), auction.item());
                    Player seller = Bukkit.getPlayer(auction.seller());
                    if (seller != null) messages.send(seller, "expired");
                }
                record(auction.seller(), auction.sellerName(), auction, TransactionType.EXPIRE, 0,
                        auction.currency(), auction.displayName(), "");
                Bukkit.getPluginManager().callEvent(new AuctionExpireEvent(auction, winner));
                discord.send("expiration", messages.get("discord.expired", values("item", auction.displayName())),
                        auction.sellerName() + " — " + auction.displayName());
            }
        } finally {
            lock.unlock();
        }
    }

    private double tax(double price) {
        double percent = Math.max(0, Math.min(100, config.decimal("settings.tax-percent", 0)));
        return price * (percent / 100.0);
    }

    private boolean hasSpace(Player player, ItemStack item) {
        if (item == null) return true;
        for (ItemStack content : player.getInventory().getStorageContents()) {
            if (content == null) return true;
            if (content.isSimilar(item) && content.getAmount() + item.getAmount() <= content.getMaxStackSize()) return true;
        }
        return false;
    }

    private boolean sameItemIgnoringAmount(ItemStack first, ItemStack second) {
        if (first == null || second == null) return first == second;
        ItemStack a = first.clone();
        ItemStack b = second.clone();
        a.setAmount(1);
        b.setAmount(1);
        return a.isSimilar(b);
    }

    private boolean duplicateListing(UUID seller, ItemStack item) {
        String signature = ItemSignature.of(item);
        if (signature.isEmpty()) return false;
        for (AuctionItem auction : auctions.values()) {
            if (!auction.seller().equals(seller) || !auction.isActive()) continue;
            if (auction.type() == AuctionType.BUY_REQUEST) continue;
            if (signature.equals(ItemSignature.of(auction.item()))) return true;
        }
        return false;
    }

    private void removeFromHand(Player player, int amount) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) return;
        int left = hand.getAmount() - Math.max(0, amount);
        if (left <= 0) player.getInventory().setItemInMainHand(null);
        else {
            hand.setAmount(left);
            player.getInventory().setItemInMainHand(hand);
        }
    }

    private void restore(Player player, ItemStack item) {
        if (item == null) return;
        if (player == null) return;
        if (!player.isOnline()) {
            addClaim(player.getUniqueId(), item);
            return;
        }
        Map<Integer, ItemStack> left = player.getInventory().addItem(item);
        for (ItemStack stack : left.values()) addClaim(player.getUniqueId(), stack);
    }

    private void restore(UUID owner, ItemStack item) {
        if (item == null) return;
        Player online = Bukkit.getPlayer(owner);
        if (online == null) addClaim(owner, item);
        else restore(online, item);
    }

    private void deliver(final UUID owner, final ItemStack item) {
        if (item == null) return;
        final Player online = Bukkit.getPlayer(owner);
        if (online == null) {
            addClaim(owner, item);
            return;
        }
        Scheduler.runFor(plugin, online, new Runnable() {
            @Override
            public void run() {
                Map<Integer, ItemStack> left = online.getInventory().addItem(item);
                for (ItemStack stack : left.values()) addClaim(owner, stack);
            }
        });
    }

    private void refund(UUID owner, String currency, double amount, String descriptionKey, String item) {
        depositOrQueue(owner, currency, amount, messages.get(descriptionKey, values("item", item)));
    }

    private void depositOrQueue(UUID owner, String currency, double amount, String description) {
        if (owner == null || amount <= 0) return;
        dev.aternum.auction.economy.Currency selected = currencies.get(currency);
        OfflinePlayer player = Bukkit.getOfflinePlayer(owner);
        boolean online = player.isOnline();
        boolean offlineAllowed = selected != null && selected.allowOffline()
                && selected.provider() != null && selected.provider().supportsOffline();
        if (online || offlineAllowed) {
            if (currencies.deposit(currency, player, amount)) return;
        }
        Payout payout = new Payout(owner, currency, amount, description, System.currentTimeMillis());
        payouts.computeIfAbsent(owner, key -> new ArrayList<Payout>()).add(payout);
        storage.savePayout(payout);
    }

    /** Sends a script commission to the configured treasury, or withholds it. */
    private void depositCommission(String currency, double amount, String description) {
        UUID treasury = scripts.treasury();
        if (treasury == null) return;
        depositOrQueue(treasury, currency, amount, description);
    }

    public void addClaim(UUID owner, ItemStack item) {
        if (owner == null || item == null) return;
        List<ItemStack> list = claims.computeIfAbsent(owner, key -> new ArrayList<ItemStack>());
        list.add(item);
        if (!storage.addClaim(owner, item)) {
            plugin.getLogger().warning("Could not persist a claim for " + owner + "; it is kept in memory.");
        }
    }

    public void setClaims(UUID owner, List<ItemStack> items) {
        if (items == null) return;
        claims.put(owner, new ArrayList<>(items));
    }

    public void setPayouts(UUID owner, List<Payout> items) {
        if (items == null) return;
        payouts.put(owner, new ArrayList<>(items));
    }

    public void replaceAuctions(Collection<AuctionItem> loaded) {
        if (loaded == null) return;
        lock.lock();
        try {
            auctions.clear();
            for (AuctionItem auction : loaded) auctions.put(auction.id(), auction);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Merges a database snapshot without discarding a local write that
     * happened while the snapshot was being read.
     */
    public void mergeAuctions(Collection<AuctionItem> loaded, long loadStartedAt) {
        if (loaded == null) return;
        lock.lock();
        try {
            Set<UUID> remote = new HashSet<>();
            for (AuctionItem auction : loaded) {
                remote.add(auction.id());
                AuctionItem local = auctions.get(auction.id());
                if (local == null || auction.revision() > local.revision()) {
                    auctions.put(auction.id(), auction);
                }
            }
            for (UUID id : new ArrayList<>(auctions.keySet())) {
                if (remote.contains(id)) continue;
                Long written = localWrites.get(id);
                if (written == null || written < loadStartedAt) auctions.remove(id);
            }
            localWrites.keySet().removeIf(id -> !auctions.containsKey(id));
        } finally {
            lock.unlock();
        }
    }

    private boolean persistCreate(AuctionItem auction) {
        boolean success = storage.createAuction(auction);
        if (success) localWrites.put(auction.id(), System.currentTimeMillis());
        return success;
    }

    private boolean persistUpdate(AuctionItem auction) {
        boolean success = storage.updateAuction(auction);
        if (success) localWrites.put(auction.id(), System.currentTimeMillis());
        return success;
    }

    public List<AuctionItem> query(AuctionFilter filter, AuctionSort sort) {
        List<AuctionItem> result = new ArrayList<>();
        for (AuctionItem auction : auctions.values()) {
            if (!auction.isActive()) continue;
            if (!visible(auction)) continue;
            if (filter == null || filter.matches(auction)) result.add(auction);
        }
        Collections.sort(result, comparator(sort));
        return result;
    }

    private boolean visible(AuctionItem auction) {
        if (!config.multiServer() || config.showAllServers()) return true;
        return auction.server().isEmpty() || auction.server().equalsIgnoreCase(config.serverId());
    }

    private Comparator<AuctionItem> comparator(AuctionSort sort) {
        switch (sort) {
            case OLDEST:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Long.compare(first.createdAt(), second.createdAt()); }
                };
            case CHEAPEST:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Double.compare(first.currentPrice(), second.currentPrice()); }
                };
            case EXPENSIVE:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Double.compare(second.currentPrice(), first.currentPrice()); }
                };
            case ENDING:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Long.compare(first.expiresAt(), second.expiresAt()); }
                };
            case VIEWS:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Integer.compare(second.views(), first.views()); }
                };
            case CURRENCY:
                return new Comparator<AuctionItem>() {
                    @Override
                    public int compare(AuctionItem first, AuctionItem second) {
                        int currency = first.currency().compareToIgnoreCase(second.currency());
                        return currency != 0 ? currency : Double.compare(first.currentPrice(), second.currentPrice());
                    }
                };
            default:
                return new Comparator<AuctionItem>() {
                    @Override public int compare(AuctionItem first, AuctionItem second) { return Long.compare(second.createdAt(), first.createdAt()); }
                };
        }
    }

    public int count(UUID seller) {
        int count = 0;
        for (AuctionItem auction : auctions.values()) {
            if (auction.seller().equals(seller) && auction.isActive()) count++;
        }
        return count;
    }

    public int countVisible(UUID seller) {
        int count = 0;
        for (AuctionItem auction : auctions.values()) {
            if (auction.seller().equals(seller) && auction.isActive() && visible(auction)) count++;
        }
        return count;
    }

    public int activeCount() {
        int count = 0;
        for (AuctionItem auction : auctions.values()) if (auction.isActive()) count++;
        return count;
    }

    public int purge(int days) {
        long threshold = System.currentTimeMillis() - Math.max(0, days) * 86400000L;
        int removed = 0;
        lock.lock();
        try {
            for (AuctionItem auction : new ArrayList<>(auctions.values())) {
                if (auction.expiresAt() > threshold) continue;
                if (config.multiServer() && !auction.server().isEmpty()
                        && !auction.server().equalsIgnoreCase(config.serverId())) continue;
                if (!storage.reserveAuction(auction.id(), auction.revision())) {
                    auctions.remove(auction.id());
                    continue;
                }
                auctions.remove(auction.id());
                if (auction.type() == AuctionType.BUY_REQUEST) {
                    depositOrQueue(auction.seller(), auction.currency(), auction.price(),
                            messages.get("payout.request-expired", values("item", auction.displayName())));
                    record(auction.seller(), auction.sellerName(), auction, TransactionType.REFUND,
                            auction.price(), auction.currency(), auction.displayName(), "");
                } else if (auction.type() == AuctionType.BID && auction.topBidder() != null) {
                    deliver(auction.topBidder(), auction.item());
                    double tax = tax(auction.topBid());
                    depositOrQueue(auction.seller(), auction.currency(), auction.topBid() - tax,
                            messages.get("payout.auction-end", values("item", auction.displayName())));
                    record(auction.seller(), auction.sellerName(), auction, TransactionType.SALE,
                            auction.topBid() - tax, auction.currency(), auction.displayName(), auction.topBidderName());
                } else {
                    restore(auction.seller(), auction.item());
                }
                removed++;
            }
        } finally {
            lock.unlock();
        }
        return removed;
    }

    public AuctionItem get(UUID id) {
        AuctionItem auction = auctions.get(id);
        return auction == null ? null : auction.copy();
    }

    public Collection<AuctionItem> active() {
        List<AuctionItem> result = new ArrayList<>();
        for (AuctionItem auction : auctions.values()) {
            if (auction.isActive() && visible(auction)) result.add(auction.copy());
        }
        return result;
    }

    public void incrementViews(UUID id) {
        AuctionItem auction = auctions.get(id);
        if (auction == null || !auction.isActive()) return;
        auction.incrementViews();
        dirtyViews.add(id);
    }

    private void flushViews() {
        if (dirtyViews.isEmpty()) return;
        List<UUID> flushed = new ArrayList<>();
        for (UUID id : dirtyViews) {
            AuctionItem auction = auctions.get(id);
            if (auction == null) continue;
            storage.updateAuctionViews(id, auction.views());
            flushed.add(id);
        }
        dirtyViews.removeAll(flushed);
    }

    public List<Transaction> history(UUID player, int limit) {
        List<Transaction> result = new ArrayList<>(history.getOrDefault(player, Collections.<Transaction>emptyList()));
        Collections.sort(result, new Comparator<Transaction>() {
            @Override public int compare(Transaction first, Transaction second) { return Long.compare(second.createdAt(), first.createdAt()); }
        });
        if (result.size() > limit) return new ArrayList<>(result.subList(0, Math.max(0, limit)));
        return result;
    }

    public int historyCount(UUID player) {
        return history.getOrDefault(player, Collections.<Transaction>emptyList()).size();
    }

    public List<ItemStack> claims(UUID player) {
        return new ArrayList<>(claims.getOrDefault(player, Collections.<ItemStack>emptyList()));
    }

    public List<Payout> payouts(UUID player) {
        return new ArrayList<>(payouts.getOrDefault(player, Collections.<Payout>emptyList()));
    }

    public int pendingCount(UUID player) {
        return claims(player).size() + payouts(player).size();
    }

    public void importAuction(AuctionItem auction) {
        if (persistCreate(auction)) auctions.put(auction.id(), auction);
    }

    public String format(String currency, double amount) {
        return currencies.format(currency, amount);
    }

    public String currencyName(String currency) {
        return currencies.displayName(currency);
    }

    public Map<String, String> placeholders(AuctionItem auction) {
        int amount = auction.item() == null ? 0 : auction.item().getAmount();
        return values(
                "item", auction.displayName(),
                "price", format(auction.currency(), auction.price()),
                "unit_price", format(auction.currency(), amount <= 0 ? auction.price() : auction.price() / amount),
                "current", format(auction.currency(), auction.currentPrice()),
                "seller", auction.sellerName(),
                "buyer", "",
                "player", auction.sellerName(),
                "amount", String.valueOf(amount),
                "currency", currencyName(auction.currency()),
                "currency_id", auction.currency(),
                "server", auction.server() == null || auction.server().isEmpty() ? config.serverId() : auction.server()
        );
    }

    private void announceListing(AuctionItem auction, Map<String, String> placeholders) {
        if (!config.bool("settings.announce.enabled", true)) return;
        if (auction.price() < config.decimal("settings.announce.min-price", 1000)) return;
        messages.broadcast(auction.type() == AuctionType.BUY_REQUEST ? "announce-request" : "announce-listing",
                placeholders);
    }

    private void announcePurchase(AuctionItem auction, Map<String, String> placeholders) {
        if (!config.bool("settings.announce.enabled", true)) return;
        if (auction.price() < config.decimal("settings.announce.min-price", 1000)) return;
        messages.broadcast("announce-purchase", placeholders);
    }

    private void record(UUID player, String playerName, AuctionItem auction, TransactionType type,
                        double amount, String currency, String itemName, String counterparty) {
        Transaction transaction = new Transaction(UUID.randomUUID(), player, playerName,
                auction == null ? null : auction.id(), type, amount, currency, itemName, counterparty,
                System.currentTimeMillis(), auction == null ? null : auction.item());
        List<Transaction> list = history.computeIfAbsent(player, key -> new ArrayList<Transaction>());
        list.add(transaction);
        if (list.size() > config.integer("settings.history-limit", 500)) list.remove(0);
        storage.addTransaction(transaction);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!claims(player.getUniqueId()).isEmpty() || !payouts(player.getUniqueId()).isEmpty()) {
            messages.send(player, "pending-claims");
        }
    }

    public static Map<String, String> values(String... values) {
        Map<String, String> result = new HashMap<>();
        for (int index = 0; index + 1 < values.length; index += 2) result.put(values[index], values[index + 1]);
        return result;
    }
}
