package com.flipsmart.session;

/**
 * Tracks the wall-clock session start and accumulated logged-in time, excluding
 * spans the player was logged out. Poll {@link #update(boolean, long)} with the
 * current login state; read elapsed logged-in time with {@link #activeMs(long)}.
 * Pure and deterministic — every "now" is injected so it unit-tests without a
 * real clock.
 */
public final class SessionClock
{
	private long sessionStartMs;
	private long accumulatedActiveMs;
	private boolean loggedIn;
	private long loginStartMs;

	public SessionClock(long sessionStartMs)
	{
		this.sessionStartMs = sessionStartMs;
	}

	public long startMs()
	{
		return sessionStartMs;
	}

	/** Restart the session from {@code nowMs}, keeping the current login state. */
	public void reset(long nowMs)
	{
		sessionStartMs = nowMs;
		accumulatedActiveMs = 0L;
		loginStartMs = nowMs;
	}

	public void update(boolean loggedIn, long nowMs)
	{
		if (loggedIn && !this.loggedIn)
		{
			loginStartMs = nowMs;
		}
		else if (!loggedIn && this.loggedIn)
		{
			accumulatedActiveMs += Math.max(0L, nowMs - loginStartMs);
		}
		this.loggedIn = loggedIn;
	}

	public long activeMs(long nowMs)
	{
		long openSpan = loggedIn ? Math.max(0L, nowMs - loginStartMs) : 0L;
		return accumulatedActiveMs + openSpan;
	}
}
