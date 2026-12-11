package dev.aternum.auction.api.event;

import dev.aternum.auction.model.AuctionItem;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/**
 * Fired after a buy request has been created.
 */
public class AuctionPostRequestEvent extends AuctionEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Player requester;

    public AuctionPostRequestEvent(Player requester, AuctionItem auction) {
        super(auction);
        this.requester = requester;
    }

    public Player getRequester() { return requester; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
