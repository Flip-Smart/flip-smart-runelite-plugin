package com.flipsmart.recommend;

import lombok.EqualsAndHashCode;
import lombok.Value;

/** What to prompt next. Two decisions are equal when they prompt the same action, whatever their age. */
@Value
public class ActionDecision
{
	public static final ActionDecision IDLE =
		new ActionDecision(ActionKind.IDLE, ActionStep.NONE, -1, -1, 0L);

	ActionKind kind;
	ActionStep step;
	int itemId;
	int slot;
	@EqualsAndHashCode.Exclude
	long detectedAtMillis;
}
