package com.flipsmart.recommend;

import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.util.GeTax;
import lombok.extern.slf4j.Slf4j;

/**
 * Smart-sell pricing decisions for active flips. Stateless and free of any UI
 * dependency: every method takes the data it needs as primitives or domain
 * objects and returns a price (or a strategy decision) the panel renders.
 */
@Slf4j
public final class SmartSellPricer
{
	private SmartSellPricer()
	{
		// Utility class - prevent instantiation
	}

	/**
	 * Calculate the minimum profitable sell price for an active flip.
	 * This is the price that would result in zero profit after tax.
	 * Formula: minSellPrice = min(buyPrice / (1 - taxRate), buyPrice + tax cap)
	 * Adding 1gp ensures a small profit.
	 *
	 * @return {@code 0} when {@code buyPrice} is non-positive. A missing cost basis is not a
	 *         free position: it has no computable breakeven, and reading it as one yields 1gp.
	 */
	public static long calculateMinProfitableSellPrice(long buyPrice)
	{
		if (buyPrice <= 0)
		{
			return 0;
		}
		if (GeTax.isHardcoreWorld())
		{
			return buyPrice + 1;
		}
		return Math.min((long) Math.ceil(buyPrice / 0.98), buyPrice + GeTax.GE_TAX_CAP) + 1;
	}

	/**
	 * Resolve the sell price to show, or {@code null} when no source knows one.
	 *
	 * <p>Returning null is deliberate: callers must drop the prompt rather than surface a
	 * fabricated number. Every price this returns traces to the player's own basis, the
	 * original recommendation, or live market data.</p>
	 */
	public static Long calculateSmartSellPrice(ActiveFlip flip, Long currentMarketPrice)
	{
		long buyPrice = flip.getAverageBuyPrice();
		if (buyPrice <= 0)
		{
			return priceWithoutBasis(flip, currentMarketPrice);
		}
		return priceFromBasis(flip, currentMarketPrice, calculateMinProfitableSellPrice(buyPrice));
	}

	private static Long priceWithoutBasis(ActiveFlip flip, Long currentMarketPrice)
	{
		Long target = flip.getRecommendedSellPrice();
		if (isPositive(target))
		{
			return target;
		}
		log.warn("No cost basis for item {} ({}); falling back to market",
			flip.getItemId(), flip.getItemName());
		return isPositive(currentMarketPrice) ? currentMarketPrice : null;
	}

	private static Long priceFromBasis(ActiveFlip flip, Long currentMarketPrice, long minProfitablePrice)
	{
		Long recommended = flip.getRecommendedSellPrice();
		if (atLeast(recommended, minProfitablePrice))
		{
			return recommended;
		}
		if (atLeast(currentMarketPrice, minProfitablePrice))
		{
			return currentMarketPrice;
		}
		return isPositive(recommended) ? recommended : minProfitablePrice;
	}

	/**
	 * Last-resort sell price from the cost basis alone: the live instant-buy price when it clears
	 * breakeven, so a winning position is never priced at breakeven; otherwise the minimum
	 * profitable price. {@code 0} when the basis is unknown.
	 */
	public static long basisFallbackPrice(long buyPrice, Long marketHigh)
	{
		long minProfitable = calculateMinProfitableSellPrice(buyPrice);
		if (minProfitable > 0 && atLeast(marketHigh, minProfitable))
		{
			return marketHigh;
		}
		return minProfitable;
	}

	private static boolean isPositive(Long value)
	{
		return value != null && value > 0;
	}

	private static boolean atLeast(Long value, long threshold)
	{
		return value != null && value >= threshold;
	}
}
