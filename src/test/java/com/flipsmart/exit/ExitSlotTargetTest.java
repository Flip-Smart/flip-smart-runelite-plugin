package com.flipsmart.exit;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ExitSlotTargetTest
{
	@Test
	public void sellTargetStartsPending()
	{
		ExitSlotTarget t = new ExitSlotTarget(0, 561, "Nature rune", false, 200);
		assertFalse(t.isBuy());
		assertEquals(ExitPhase.PENDING, t.getPhase());
		assertEquals(200, t.getBuyBasis());
	}

	@Test
	public void buyTargetStartsPendingCancel()
	{
		ExitSlotTarget t = new ExitSlotTarget(3, 4151, "Abyssal whip", true, 1_500_000);
		assertTrue(t.isBuy());
		assertEquals(ExitPhase.PENDING_CANCEL, t.getPhase());
	}

	@Test
	public void phaseIsMutable()
	{
		ExitSlotTarget t = new ExitSlotTarget(1, 2, "x", false, 10);
		t.setPhase(ExitPhase.DONE);
		assertEquals(ExitPhase.DONE, t.getPhase());
	}
}
