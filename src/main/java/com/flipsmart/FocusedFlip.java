package com.flipsmart;
import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.util.GeTax;

import lombok.Data;

/**
 * Represents a flip that the user has selected as their current focus.
 * This can be either a recommended flip (buying step) or an active flip (selling step).
 */
@Data
public class FocusedFlip
{
	/**
	 * The step of the flip process
	 */
	public enum FlipStep
	{
		BUY,  // Need to buy the item
		SELL  // Already bought, need to sell
	}

	private final int itemId;
	private final String itemName;
	private final FlipStep step;
	
	// Buy step fields
	private final long buyPrice;
	private final int buyQuantity;
	
	// Sell step fields
	private final long sellPrice;
	private final int sellQuantity;
	
	/**
	 * Create a FocusedFlip for the BUY step (from a recommendation)
	 */
	public static FocusedFlip forBuy(int itemId, String itemName, long buyPrice, int buyQuantity, long sellPrice)
	{
		return forBuy(itemId, itemName, buyPrice, buyQuantity, sellPrice, 0);
	}
	
	/**
	 * Create a FocusedFlip for the BUY step with price offset applied
	 * @param priceOffset Positive offset = buy higher to fill faster
	 */
	public static FocusedFlip forBuy(int itemId, String itemName, long buyPrice, int buyQuantity, long sellPrice, int priceOffset)
	{
		// Apply offset: add to buy price (pay more to fill faster)
		long adjustedBuyPrice = Math.max(1, buyPrice + priceOffset);
		// Also adjust sell price by subtracting offset (sell lower to fill faster)
		long adjustedSellPrice = Math.max(1, sellPrice - priceOffset);
		
		return new FocusedFlip(
			itemId,
			itemName,
			FlipStep.BUY,
			adjustedBuyPrice,
			buyQuantity,
			adjustedSellPrice,
			0  // No sell quantity yet
		);
	}
	
	/**
	 * Create a FocusedFlip for the SELL step (from an active flip)
	 */
	public static FocusedFlip forSell(int itemId, String itemName, long sellPrice, int sellQuantity)
	{
		return forSell(itemId, itemName, sellPrice, sellQuantity, 0);
	}
	
	/**
	 * Create a FocusedFlip for the SELL step with price offset applied
	 * @param priceOffset Positive offset = sell lower to fill faster
	 */
	public static FocusedFlip forSell(int itemId, String itemName, long sellPrice, int sellQuantity, int priceOffset)
	{
		return forSell(itemId, itemName, sellPrice, sellQuantity, priceOffset, 0);
	}

	/**
	 * SELL step with the price offset applied, never letting the offset push a price that
	 * clears breakeven below it. A deliberate below-breakeven exit keeps the full offset.
	 * @param buyBasis average buy price per item; {@code 0} when unknown (no floor)
	 */
	public static FocusedFlip forSell(int itemId, String itemName, long sellPrice, int sellQuantity, int priceOffset, long buyBasis)
	{
		long adjustedSellPrice = Math.max(1, sellPrice - priceOffset);
		long breakeven = buyBasis > 0 ? GeTax.breakevenSellPrice(itemId, buyBasis) : 0;
		if (sellPrice >= breakeven)
		{
			adjustedSellPrice = Math.max(adjustedSellPrice, breakeven);
		}
		
		return new FocusedFlip(
			itemId,
			itemName,
			FlipStep.SELL,
			0,  // Not relevant for selling
			0,
			adjustedSellPrice,
			sellQuantity
		);
	}
	
	/**
	 * Get the price relevant to the current step
	 */
	public long getCurrentStepPrice()
	{
		return step == FlipStep.BUY ? buyPrice : sellPrice;
	}
	
	/**
	 * Get the quantity relevant to the current step
	 */
	public int getCurrentStepQuantity()
	{
		return step == FlipStep.BUY ? buyQuantity : sellQuantity;
	}
	
	/**
	 * Check if we're in the buying step
	 */
	public boolean isBuying()
	{
		return step == FlipStep.BUY;
	}
	
	/**
	 * Check if we're in the selling step
	 */
	public boolean isSelling()
	{
		return step == FlipStep.SELL;
	}

	/**
	 * Calculate the expected profit for a recommendation after applying the price offset.
	 * This matches the profit shown in the Flip Assist overlay.
	 */
	public static long calculateAdjustedProfit(FlipRecommendation rec, int priceOffset)
	{
		long adjBuy = Math.max(1, rec.getRecommendedBuyPrice() + priceOffset);
		long adjSell = Math.max(1, rec.getRecommendedSellPrice() - priceOffset);
		long margin = adjSell - adjBuy;
		int geTax = GeTax.taxFor(rec.getItemId(), adjSell);
		return (margin - geTax) * rec.getRecommendedQuantity();
	}

	/**
	 * Whether a recommendation clears the user's minimum-profit and minimum-volume
	 * filters. Flip Finder's list ({@code FlipFinderPanel.shouldDisplay}) and the
	 * Flip Assist queue ({@code AutoRecommendService}) share this predicate so both
	 * surface the same items.
	 */
	public static boolean passesRecommendationFilters(FlipRecommendation rec, int priceOffset, int minProfit, int minVolume)
	{
		return calculateAdjustedProfit(rec, priceOffset) >= minProfit
			&& rec.getDailyVolume() >= minVolume;
	}
}

