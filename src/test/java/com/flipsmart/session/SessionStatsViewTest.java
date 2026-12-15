package com.flipsmart.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class SessionStatsViewTest
{
	@Test
	public void defaultsToExpanded()
	{
		SessionStatsView view = new SessionStatsView();
		assertFalse(view.isCollapsed());
		assertTrue(bodyPanel(view).isVisible());
	}

	@Test
	public void restoringCollapsedStateDoesNotNotifyListener()
	{
		SessionStatsView view = new SessionStatsView();
		AtomicReference<Boolean> notified = new AtomicReference<>(null);
		view.setToggleListener(notified::set);

		view.setCollapsed(true);

		assertTrue(view.isCollapsed());
		assertNull("programmatic restore must not fire the persist callback", notified.get());
	}

	@Test
	public void toggleFlipsStateAndReportsIt()
	{
		SessionStatsView view = new SessionStatsView();
		AtomicReference<Boolean> notified = new AtomicReference<>(null);
		view.setToggleListener(notified::set);

		clickHeader(view);
		assertTrue(view.isCollapsed());
		assertEquals(Boolean.TRUE, notified.get());

		clickHeader(view);
		assertFalse(view.isCollapsed());
		assertEquals(Boolean.FALSE, notified.get());
	}

	@Test
	public void resetControlFiresListenerWithoutToggling()
	{
		SessionStatsView view = new SessionStatsView();
		AtomicInteger resets = new AtomicInteger();
		AtomicReference<Boolean> toggled = new AtomicReference<>(null);
		view.setResetListener(resets::incrementAndGet);
		view.setToggleListener(toggled::set);

		press(view.getResetControl());

		assertEquals(1, resets.get());
		assertFalse(view.isCollapsed());
		assertNull("reset must not toggle the block", toggled.get());
	}

	@Test
	public void resetControlOnlyShowsWhileExpanded()
	{
		SessionStatsView view = new SessionStatsView();
		assertTrue(view.getResetControl().isVisible());

		view.setCollapsed(true);
		assertFalse(view.getResetControl().isVisible());

		view.setCollapsed(false);
		assertTrue(view.getResetControl().isVisible());
	}

	/** The body panel is the root container's second child, after the header. */
	private static java.awt.Component bodyPanel(SessionStatsView view)
	{
		java.awt.Container root = (java.awt.Container) view.getComponent();
		return root.getComponent(1);
	}

	/** Drive the header's mouse listener the way a user click would. */
	private static void clickHeader(SessionStatsView view)
	{
		java.awt.Container root = (java.awt.Container) view.getComponent();
		press(root.getComponent(0));
	}

	private static void press(java.awt.Component target)
	{
		java.awt.event.MouseListener[] listeners = target.getMouseListeners();
		java.awt.event.MouseEvent press = new java.awt.event.MouseEvent(
			target, java.awt.event.MouseEvent.MOUSE_PRESSED, 0L, 0, 1, 1, 1, false);
		for (java.awt.event.MouseListener listener : listeners)
		{
			listener.mousePressed(press);
		}
	}
}
