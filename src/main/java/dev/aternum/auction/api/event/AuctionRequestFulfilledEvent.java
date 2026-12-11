package dev.aternum.auction.api.event;

import dev.aternum.auction.model.AuctionItem;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/**
 * Fired after a player fulfilled a buy request (fully or partially).
 */
public class AuctionRequestFulfilledEvent extends AuctionEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Player seller;
    private final AuctionItem request;
    private final double payout;

    public AuctionRequestFulfilledEvent(Player seller, AuctionItem request, double payout) {
        super(request);
        this.seller = seller;
        this.request = request;
        this.payout = payout;
    }

    public Player getSeller() { return seller; }
    public AuctionItem getRequest() { return request; }
    public double getPayout() { return payout; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
