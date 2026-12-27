package com.flipsmart.trading;

import com.flipsmart.util.GeTax;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

/**
 * Market-based metrics for an active-flip card row (margin, ROI, profit potential,
 * total tax, break-even position). Pure: a function of the supplied prices and
 * quantities, independent of Swing state.
 */
public final class ActiveFlipCardMetrics
{
	@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
	public static final class Result
	{
		public final long margin;
		public final double roi;
		public final long totalTax;
		public final long positionNetPerUnit;
	}

	private ActiveFlipCardMetrics()
	{
	}

	/**
	 * @param low             current market low (instant-buy target)
	 * @param high            current market high (instant-sell target)
	 * @param itemId          item id, for the GE tax-exempt list
	 * @param averageBuyPrice player's average buy price for the flip
	 * @param realizedSoldQuantity units already sold and realized this flip
	 * @param remainingQuantity    units still held (flip.getTotalQuantity())
	 */
	public static Result compute(long low, long high, int itemId, long averageBuyPrice,
		int realizedSoldQuantity, int remainingQuantity)
	{
		long margin = high - low;
		double roi = low > 0 ? (margin * 100.0) / low : 0.0;
		long fullQuantity = (long) realizedSoldQuantity + remainingQuantity;
		int perItemTax = GeTax.taxFor(itemId, high);
		long totalTax = (long) perItemTax * fullQuantity;
		long positionNetPerUnit = high - averageBuyPrice - perItemTax;

		return new Result(margin, roi, totalTax, positionNetPerUnit);
	}
}
