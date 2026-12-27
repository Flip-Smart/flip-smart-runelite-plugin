package com.flipsmart;

import com.flipsmart.api.dto.Dtos.WikiPrice;
import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.util.BuyPriceLookup;
import com.flipsmart.util.GeTax;
import com.flipsmart.util.GpUtils;
import java.text.NumberFormat;
import java.util.List;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayPriority;

import java.awt.*;

/**
 * Overlay that draws timer and competitiveness indicators directly on the
 * native Grand Exchange interface slots.
 */
public class GrandExchangeSlotOverlay extends Overlay
{
	// GE Interface constants
	private static final int GE_INTERFACE_GROUP = 465;

	// The main offer container shows all GE slots - child IDs for slot containers
	// These are the container widgets for each GE slot (0-7)
	// Widget 465.7 through 465.14 are the slot containers in the main view
	private static final int GE_SLOT_CONTAINER_START = 7;

	// GE offer setup panel and button widget IDs
	private static final int GE_OFFER_CONTAINER = 26;       // The offer setup container widget
	private static final int GE_OFFER_QUANTITY_BUTTON_CHILD = 51;  // Child ID for "Set quantity" button
	private static final int GE_OFFER_PRICE_BUTTON_CHILD = 54;     // Child ID for "Set price" button
	private static final int GE_OFFER_CONFIRM_BUTTON_CHILD = 58;   // Child ID for "Confirm" button

	// Main GE panel: buy/sell button child IDs within each slot widget (465.7-14)
	// Discovered via RuneLite Widget Inspector
	private static final int GE_SLOT_BUY_BUTTON_CHILD = 0;   // Buy button within empty slot
	private static final int GE_SLOT_SELL_BUTTON_CHILD = 1;  // Sell button within empty slot

	// Maximum number of GE slots available to a player
	private static final int GE_MAX_SLOTS = 8;

	// Colors - designed to blend with GE's brown/tan color scheme
	private static final Color COLOR_FLIP_ASSIST_GLOW = new Color(255, 185, 50);  // Orange glow for flip assist

	// Adjustment highlight color — amber pulse to draw attention without conflicting with red/green
	private static final String DIVIDER = "---";
	private static final NumberFormat NUMBER_FORMAT = NumberFormat.getIntegerInstance();

	// Slots with pending adjustment recommendations
	private final java.util.Set<Integer> adjustmentHighlights = java.util.concurrent.ConcurrentHashMap.newKeySet();

	// Slots whose orange box must persist across focus changes because the player skipped
	// their maintenance action and it is still within its cooldown. Transient clears
	// (clearAllAdjustmentHighlights) deliberately leave these alone; they are dropped only
	// when the cooldown expires or the offer is acted on / leaves the GE.
	private final java.util.Set<Integer> stickyAdjustmentSlots = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private final Client client;
	private final FlipSmartConfig config;
	private final FlipSmartPlugin plugin;

	@Inject
	private GrandExchangeSlotOverlay(Client client, FlipSmartConfig config, FlipSmartPlugin plugin)
	{
		this.client = client;
		this.config = config;
		this.plugin = plugin;

		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
		setPriority(OverlayPriority.LOW);
	}

	/**
	 * Set an adjustment highlight on a GE slot to draw attention to a stale offer.
	 */
	public void setAdjustmentHighlight(int slot)
	{
		adjustmentHighlights.add(slot);
	}

	/**
	 * Clear the adjustment highlight for a GE slot.
	 */
	public void clearAdjustmentHighlight(int slot)
	{
		adjustmentHighlights.remove(slot);
	}

	/**
	 * Clear all transient adjustment highlights (e.g., on a focus change). Sticky
	 * highlights kept for a skipped-but-cooling action are intentionally preserved.
	 */
	public void clearAllAdjustmentHighlights()
	{
		adjustmentHighlights.clear();
	}

	/**
	 * Keep a slot's orange box lit across focus changes while its skipped action cools
	 * down.
	 */
	public void setStickyAdjustmentHighlight(int slot)
	{
		stickyAdjustmentSlots.add(slot);
	}

	/**
	 * Drop the sticky highlight for a slot (cooldown expired, or the offer was acted on).
	 */
	public void clearStickyAdjustmentHighlight(int slot)
	{
		stickyAdjustmentSlots.remove(slot);
	}

	public boolean hasAdjustmentHighlight(int slot)
	{
		return adjustmentHighlights.contains(slot) || stickyAdjustmentSlots.contains(slot);
	}

	/**
	 * Full reset of every highlight, transient and sticky (e.g., on logout or when
	 * auto-mode stops).
	 */
	public void resetAllHighlights()
	{
		adjustmentHighlights.clear();
		stickyAdjustmentSlots.clear();
	}

	/**
	 * Get the competitive color (green or blue for colorblind mode)
	 */
	private Color getCompetitiveColor()
	{
		return (config.colorblindMode() ? SlotBorderTint.BLUE : SlotBorderTint.GREEN).getColor();
	}

	/**
	 * Get the uncompetitive color (red or orange for colorblind mode)
	 */
	private Color getUncompetitiveColor()
	{
		return (config.colorblindMode() ? SlotBorderTint.ORANGE : SlotBorderTint.RED).getColor();
	}

	@Override
	public Dimension render(Graphics2D graphics)
	{
		if (!isGEInterfaceOpen())
		{
			return null;
		}

		// Ensure wiki prices are loaded for competitiveness indicators
		plugin.refreshWikiPrices();

		setupGraphics(graphics);
		renderFlipAssistHighlights(graphics);

		if (!hasAnySlotFeaturesEnabled())
		{
			return null;
		}

		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		if (offers == null)
		{
			return null;
		}

		net.runelite.api.Point mouse = client.getMouseCanvasPosition();
		GrandExchangeOffer hovered = null;
		for (int slot = 0; slot < Math.min(offers.length, GE_MAX_SLOTS); slot++)
		{
			Rectangle bounds = offers[slot].getState() == GrandExchangeOfferState.EMPTY ? null : visibleBounds(getSlotWidget(slot));
			if (bounds == null)
			{
				continue;
			}
			renderAmberGlow(graphics, bounds, slot);
			if (mouse != null && bounds.contains(mouse.getX(), mouse.getY()))
			{
				hovered = offers[slot];
			}
		}
		if (hovered != null)
		{
			drawPriceTooltip(graphics, mouse.getX() + 15, mouse.getY() - 30, hovered);
		}

		return null;
	}

	/**
	 * Check if the GE interface is currently open
	 */
	private boolean isGEInterfaceOpen()
	{
		Widget geMainWidget = client.getWidget(GE_INTERFACE_GROUP, 0);
		return geMainWidget != null && !geMainWidget.isHidden();
	}

	/**
	 * Setup graphics rendering hints
	 */
	private void setupGraphics(Graphics2D graphics)
	{
		graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
	}

	/**
	 * Render flip assist button highlights if enabled
	 */
	private void renderFlipAssistHighlights(Graphics2D graphics)
	{
		if (config.highlightGEWidgets() && plugin.isFlipAssistActive())
		{
			drawFlipAssistButtonHighlights(graphics);
		}
	}

	/**
	 * Check if any GE slot features are enabled
	 */
	private boolean hasAnySlotFeaturesEnabled()
	{
		return config.showOfferTimers() || config.showCompetitivenessIndicators() || config.highlightSlotBorders();
	}

	/**
	 * Render the amber Flip Assist glow for the slot, if any. The competitiveness border and the
	 * timer are native widget manipulations (GeSlotWidgetDecorator), not drawn here, so they always
	 * sit under the game's hover text.
	 */
	private void renderAmberGlow(Graphics2D graphics, Rectangle bounds, int slot)
	{
		// A current-action highlight (bright amber pulse) always wins over a skipped-item
		// reminder on the same slot; a sticky-only slot renders dimmed so it reads as
		// secondary and never competes with the slot the Flip Assist panel is prompting.
		if (adjustmentHighlights.contains(slot))
		{
			drawOrangeGlow(graphics, bounds);
		}
		else if (stickyAdjustmentSlots.contains(slot))
		{
			drawDimReminderGlow(graphics, bounds);
		}
	}

	private Long getBuyPriceForItem(int itemId, int quantity)
	{
		return BuyPriceLookup.findAverageBuyPriceWithFallback(
			plugin.getCurrentActiveFlips(), plugin.getCycleBasisForItem(itemId, quantity),
			plugin.getOfferRecordsForItem(itemId), itemId, plugin.getHeldQuantityForItem(itemId));
	}

	/**
	 * Get the widget for a specific GE slot (0-7)
	 */
	private Widget getSlotWidget(int slot)
	{
		return client.getWidget(GE_INTERFACE_GROUP, GE_SLOT_CONTAINER_START + slot);
	}

	/** Bounds of a widget that is on screen with a real size, or null. */
	private static Rectangle visibleBounds(Widget widget)
	{
		Rectangle bounds = widget == null || widget.isHidden() ? null : widget.getBounds();
		return bounds == null || bounds.width == 0 ? null : bounds;
	}

	/**
	 * Draw a custom tooltip with background showing real-time insta prices
	 */
	private void drawPriceTooltip(Graphics2D graphics, int x, int y, GrandExchangeOffer offer)
	{
		boolean isBuy = OfferSignal.isBuyState(offer.getState());
		int itemId = offer.getItemId();
		long offerPrice = offer.getPrice();
		WikiPrice wikiPrice = plugin.getWikiPrice(itemId);
		if (wikiPrice != null && wikiPrice.instaBuy <= 0 && wikiPrice.instaSell <= 0)
		{
			wikiPrice = null;
		}
		Long buyPrice = !isBuy && config.showProfitLoss() ? getBuyPriceForItem(itemId, offer.getTotalQuantity()) : null;

		Font originalFont = graphics.getFont();
		graphics.setFont(new Font("Arial", Font.PLAIN, 11));

		drawTooltip(graphics, x, y,
			buildTooltipLines(wikiPrice, offerPrice, buyPrice, offer.getTotalQuantity(), itemId),
			determineYourPriceColor(wikiPrice, offerPrice, isBuy));

		graphics.setFont(originalFont);
	}

	/**
	 * Build tooltip text lines based on wiki price data
	 */
	private List<String> buildTooltipLines(WikiPrice wikiPrice, long offerPrice,
		Long buyPrice, int totalQuantity, int itemId)
	{
		List<String> lines = new java.util.ArrayList<>();

		addPriceLines(lines, wikiPrice);
		lines.add("Your Price: " + NUMBER_FORMAT.format(offerPrice) + " gp");

		if (buyPrice != null && buyPrice > 0 && totalQuantity > 0)
		{
			addProfitLossLine(lines, offerPrice, buyPrice, totalQuantity, itemId);
		}

		return lines;
	}

	private void addPriceLines(List<String> lines, WikiPrice wikiPrice)
	{
		if (wikiPrice == null)
		{
			lines.add("Price data loading...");
			return;
		}
		if (wikiPrice.instaBuy > 0)
		{
			lines.add("Insta Buy: " + NUMBER_FORMAT.format(wikiPrice.instaBuy) + " gp");
		}
		if (wikiPrice.instaSell > 0)
		{
			lines.add("Insta Sell: " + NUMBER_FORMAT.format(wikiPrice.instaSell) + " gp");
		}
	}

	static void addProfitLossLine(List<String> lines, long sellPrice, long buyPrice, int totalQuantity, int itemId)
	{
		// Honor the GE tax-exempt list and the <=50gp threshold (issue #685 Bugs 3 & 4).
		// ROI uses netPnlPerItem so it automatically becomes pre-tax for exempt items
		// and post-tax for taxable ones, matching AC2 of Bug 4.
		int geTaxPerItem = GeTax.taxFor(itemId, sellPrice);
		long netPnlPerItem = sellPrice - buyPrice - geTaxPerItem;
		long totalPnl = netPnlPerItem * totalQuantity;
		double roiPercent = (netPnlPerItem / (double) buyPrice) * 100.0;

		lines.add(DIVIDER);

		String formattedPnl = formatPnlValue(totalPnl);
		String label = totalPnl >= 0 ? "Profit: " : "Loss: ";
		lines.add(label + formattedPnl + " gp (" + String.format("%.1f%%", roiPercent) + ")");
	}

	private static String formatPnlValue(long totalPnl)
	{
		if (Math.abs(totalPnl) >= 100_000)
		{
			return GpUtils.formatGPSigned(totalPnl);
		}
		String sign = totalPnl >= 0 ? "+" : "";
		return sign + NUMBER_FORMAT.format(totalPnl);
	}

	/**
	 * Determine color for user's price based on competitiveness
	 */
	private Color determineYourPriceColor(WikiPrice wikiPrice, long offerPrice, boolean isBuy)
	{
		if (wikiPrice == null)
		{
			return Color.WHITE;
		}

		boolean isCompetitive = isBuy
			? offerPrice >= wikiPrice.instaSell
			: offerPrice <= wikiPrice.instaBuy;

		return isCompetitive ? getCompetitiveColor() : getUncompetitiveColor();
	}

	/**
	 * Draw tooltip background, border and text
	 */
	private void drawTooltip(Graphics2D graphics, int x, int y, List<String> lines, Color yourPriceColor)
	{
		FontMetrics fm = graphics.getFontMetrics();
		int padding = 5;
		int dividerHeight = 6;
		int maxWidth = 0;
		int height = padding * 2;
		for (String line : lines)
		{
			boolean divider = line.equals(DIVIDER);
			height += divider ? dividerHeight : fm.getHeight();
			maxWidth = Math.max(maxWidth, divider ? 0 : fm.stringWidth(line));
		}

		graphics.setColor(new Color(30, 30, 30, 220));
		graphics.fillRoundRect(x, y, maxWidth + padding * 2, height, 4, 4);

		Color lineColor = new Color(80, 80, 80);
		graphics.setColor(lineColor);
		graphics.drawRoundRect(x, y, maxWidth + padding * 2, height, 4, 4);

		int textX = x + padding;
		int textY = y + padding + fm.getAscent();
		for (String line : lines)
		{
			if (line.equals(DIVIDER))
			{
				int dividerY = textY - fm.getAscent() + dividerHeight / 2;
				graphics.setColor(lineColor);
				graphics.drawLine(textX, dividerY, textX + maxWidth, dividerY);
				textY += dividerHeight;
				continue;
			}

			Color valueColor = line.startsWith("Your Price:") ? yourPriceColor
				: line.startsWith("Profit:") ? getCompetitiveColor()
				: line.startsWith("Loss:") ? getUncompetitiveColor()
				: Color.WHITE;
			String label = line.substring(0, line.indexOf(':') + 1);
			graphics.setColor(Color.WHITE);
			graphics.drawString(label, textX, textY);
			graphics.setColor(valueColor);
			graphics.drawString(line.substring(label.length()), textX + fm.stringWidth(label), textY);
			textY += fm.getHeight();
		}
	}

	/**
	 * Draw orange glow highlights on GE buttons based on the current flip assist step.
	 * Handles both the main GE panel (8-slot overview) and the offer setup panel.
	 */
	private void drawFlipAssistButtonHighlights(Graphics2D graphics)
	{
		FlipAssistOverlay.FlipAssistStep step = plugin.getFlipAssistStep();
		if (step == null)
		{
			return;
		}

		// Handle steps on the main GE panel (SELECT_ITEM / SELL_ITEMS)
		if (step == FlipAssistOverlay.FlipAssistStep.SELECT_ITEM ||
			step == FlipAssistOverlay.FlipAssistStep.SELL_ITEMS)
		{
			// During an Exit Trades re-list of an offer that still owns its slot, the item's own
			// slot is already highlighted — don't also glow the sell button on empty slots.
			if (step == FlipAssistOverlay.FlipAssistStep.SELL_ITEMS
				&& plugin.getExitTradesController() != null
				&& plugin.getExitTradesController().isModifyingActiveOffer())
			{
				return;
			}
			drawMainPanelButtonHighlights(graphics, step);
			return;
		}

		// Handle steps on the offer setup panel (SET_QUANTITY, SET_PRICE, CONFIRM)
		drawOfferSetupButtonHighlights(graphics, step);
	}

	/**
	 * Highlight buy/sell buttons on empty GE slots in the main 8-slot panel.
	 */
	private void drawMainPanelButtonHighlights(Graphics2D graphics, FlipAssistOverlay.FlipAssistStep step)
	{
		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		if (offers == null)
		{
			return;
		}

		int buttonChild = (step == FlipAssistOverlay.FlipAssistStep.SELECT_ITEM)
			? GE_SLOT_BUY_BUTTON_CHILD
			: GE_SLOT_SELL_BUTTON_CHILD;

		for (int slot = 0; slot < Math.min(offers.length, GE_MAX_SLOTS); slot++)
		{
			Widget slotWidget = getSlotWidget(slot);
			if (offers[slot].getState() != GrandExchangeOfferState.EMPTY
				|| slotWidget == null || slotWidget.isHidden())
			{
				continue;
			}

			Rectangle bounds = visibleBounds(slotWidget.getChild(buttonChild));
			if (bounds != null)
			{
				drawOrangeGlow(graphics, bounds);
			}
		}
	}

	/**
	 * Highlight buttons on the offer setup panel (quantity, price, confirm).
	 * Uses GE offer setup widget child IDs for quantity, price, and confirm buttons.
	 */
	private void drawOfferSetupButtonHighlights(Graphics2D graphics, FlipAssistOverlay.FlipAssistStep step)
	{
		Widget offerContainer = client.getWidget(GE_INTERFACE_GROUP, GE_OFFER_CONTAINER);
		if (offerContainer == null || offerContainer.isHidden())
		{
			return;
		}

		int childId;
		switch (step)
		{
			case SET_QUANTITY:
				childId = GE_OFFER_QUANTITY_BUTTON_CHILD;
				break;
			case SET_PRICE:
			case SET_SELL_PRICE:
				childId = GE_OFFER_PRICE_BUTTON_CHILD;
				break;
			case CONFIRM_OFFER:
			case CONFIRM_SELL:
				childId = GE_OFFER_CONFIRM_BUTTON_CHILD;
				break;
			default:
				return;
		}

		Rectangle bounds = visibleBounds(offerContainer.getChild(childId));
		if (bounds == null)
		{
			return;
		}
		// The quantity/price widgets include extra space above/below the actual button
		if (childId != GE_OFFER_CONFIRM_BUTTON_CHILD)
		{
			int shrinkAmount = bounds.height / 3;
			bounds = new Rectangle(bounds.x, bounds.y + shrinkAmount / 2, bounds.width, bounds.height - shrinkAmount);
		}
		drawOrangeGlow(graphics, bounds);
	}

	/**
	 * Draw an animated orange glow around a widget bounds
	 */
	private void drawOrangeGlow(Graphics2D graphics, Rectangle bounds)
	{
		// Calculate pulse animation
		long elapsed = System.currentTimeMillis() % 1500;
		float pulseAlpha = (float) (0.5 + 0.5 * Math.sin(elapsed / 1500.0 * 2 * Math.PI));

		// Draw outer glow layers
		for (int i = 3; i >= 1; i--)
		{
			graphics.setColor(glowColor((int) ((40 + 30 * pulseAlpha) / i)));
			graphics.setStroke(new BasicStroke(i * 2.0f));
			graphics.drawRoundRect(
				bounds.x - i * 2,
				bounds.y - i * 2,
				bounds.width + i * 4,
				bounds.height + i * 4,
				4, 4
			);
		}

		// Draw inner border
		drawGlowBorder(graphics, bounds, (int) (180 + 75 * pulseAlpha));
	}

	private static Color glowColor(int alpha)
	{
		return new Color(COLOR_FLIP_ASSIST_GLOW.getRed(), COLOR_FLIP_ASSIST_GLOW.getGreen(), COLOR_FLIP_ASSIST_GLOW.getBlue(), alpha);
	}

	private static void drawGlowBorder(Graphics2D graphics, Rectangle bounds, int alpha)
	{
		graphics.setColor(glowColor(alpha));
		graphics.setStroke(new BasicStroke(2));
		graphics.drawRoundRect(bounds.x, bounds.y, bounds.width, bounds.height, 4, 4);
	}

	/**
	 * Dimmed, non-pulsing amber border for a skipped-item reminder. Kept visually
	 * subordinate to the bright current-action glow so it reminds without competing
	 * with the slot the Flip Assist panel is actively prompting.
	 */
	private void drawDimReminderGlow(Graphics2D graphics, Rectangle bounds)
	{
		Stroke originalStroke = graphics.getStroke();
		drawGlowBorder(graphics, bounds, 90);
		graphics.setStroke(originalStroke);
	}
}
