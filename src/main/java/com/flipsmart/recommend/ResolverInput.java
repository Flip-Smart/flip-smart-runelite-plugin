package com.flipsmart.recommend;

import com.flipsmart.domain.offer.OfferRecord;
import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

@Value
@Builder
public class ResolverInput
{
	int slotLimit;
	int filledSlotCount;
	/** Next recommendation that could be bought, or -1 when there is none. */
	@Builder.Default
	int surfaceableBuyItemId = -1;
	long nowMillis;
	/**
	 * True while a just-collected item waits for a sell price that has not resolved yet, within its
	 * grace window. The free slot is then held for that sell rather than spent on a new buy.
	 */
	boolean blockBuyForPendingSell;
	@Builder.Default
	int pendingSellItemId = -1;
	/** True while Exit Trades sell-only mode is active, so the resolver moves on instead of stalling on a buy. */
	boolean buysSuppressed;
	/**
	 * True when a free-tier user is at their Flip Finder item cap. Blocks new buys only, so they can
	 * always finish the flips they have. Manual listings are not counted upstream.
	 */
	boolean flipFinderCapReached;
	@Singular("completedOffer")
	List<OfferRecord> completedAwaitingCollection;
	@Singular("staleOffer")
	List<OfferRecord> staleOffers;
	@Singular("collectedItem")
	List<CollectedItem> collectedAwaitingList;
}
