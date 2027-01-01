package io.openems.edge.scheduling.planning.advice;

import java.time.Duration;
import java.time.Instant;

/**
 * The switch-on advice for one manually switched load (Switch-on Advice spec,
 * 2027-01-02): green (it fits once the EMS has turned down what it steers),
 * orange (only with the battery's peak reserve), red (too much is on that the
 * EMS cannot steer), unknown (no room known). While the load runs its own
 * current is already in the measurement: then red means a phase is above the
 * fuse with nothing left to steer. A colour changes only after it held for
 * the delay; leaving red needs a margin of 10 % of the load. In block mode
 * {@link #allow} says whether the load may run. Plain Java, shared by the Pi
 * and the simulator.
 */
public final class SwitchOnAdvice {

	/** The advice. */
	public enum Advice {
		UNKNOWN, GREEN, ORANGE, RED
	}

	/** How a blocking load is held. */
	public enum BlockMode {
		/** Only advice, never switches. */
		ADVISE,
		/** It may only start on green or orange; a session is never cut. */
		START_ONLY,
		/** As START_ONLY, and cut as a last resort on a persistent overload. */
		ALSO_SHED
	}

	private static final double MARGIN = 0.1;

	private final double[] loadA;
	private final Duration delay;
	private final BlockMode blockMode;
	private final Duration shedDelay;
	private final Duration resumeDelay;
	private final boolean autoResume;

	private Advice shown = Advice.UNKNOWN;
	private Advice candidate;
	private Instant candidateSince;
	private int fullestPhase = -1;
	private boolean shed;
	private Instant overloadSince;
	private Instant greenSince;

	/**
	 * Creates it.
	 *
	 * @param loadA       the load's current per phase at full power, A (0 on a
	 *                    phase it is not on)
	 * @param delay       how long a new colour must hold
	 * @param blockMode   advise or block
	 * @param shedDelay   ALSO_SHED: how long an overload lasts before the cut
	 * @param resumeDelay after a cut: how long green must hold before it is
	 *                    allowed again
	 * @param autoResume  after a cut: allowed again by itself (else only by
	 *                    {@link #reset})
	 */
	public SwitchOnAdvice(double[] loadA, Duration delay, BlockMode blockMode, Duration shedDelay,
			Duration resumeDelay, boolean autoResume) {
		this.loadA = loadA.clone();
		this.delay = delay;
		this.blockMode = blockMode;
		this.shedDelay = shedDelay;
		this.resumeDelay = resumeDelay;
		this.autoResume = autoResume;
	}

	/**
	 * The load's current per phase at full power.
	 *
	 * @param powerW the load's power, W
	 * @param phases its phases, e.g. "L1L2L3" or "L2"
	 * @return the current per phase, A
	 */
	public static double[] loadCurrentA(double powerW, String phases) {
		var on = new boolean[3];
		var n = 0;
		for (var p = 0; p < 3; p++) {
			on[p] = phases != null && phases.contains("L" + (p + 1));
			n += on[p] ? 1 : 0;
		}
		if (n == 0) {
			on = new boolean[] { true, true, true };
			n = 3;
		}
		var a = new double[3];
		for (var p = 0; p < 3; p++) {
			a[p] = on[p] ? powerW / n / PhaseRoom.VOLTAGE : 0;
		}
		return a;
	}

	/**
	 * The advice right now, without the delay.
	 *
	 * @param room    the room, or null
	 * @param running whether the load runs
	 * @param margin  the extra current needed per phase, as a fraction of the
	 *                load (leaving red)
	 * @return the advice and the fullest phase (0-2, or -1)
	 */
	Object[] raw(PhaseRoom room, boolean running, double margin) {
		if (room == null) {
			return new Object[] { Advice.UNKNOWN, -1 };
		}
		var advice = Advice.GREEN;
		var fullest = -1;
		var worst = Double.MAX_VALUE;
		for (var p = 0; p < 3; p++) {
			if (this.loadA[p] <= 0) {
				continue;
			}
			var need = (running ? 0 : this.loadA[p]) + margin * this.loadA[p];
			var withSteering = room.steeredA()[p] - need;
			var withBattery = withSteering + room.batteryA()[p];
			if (withBattery < worst) {
				worst = withBattery;
				fullest = p;
			}
			var here = withSteering >= 0 ? Advice.GREEN : withBattery >= 0 ? Advice.ORANGE : Advice.RED;
			if (here.ordinal() > advice.ordinal()) {
				advice = here;
			}
		}
		return new Object[] { advice, fullest };
	}

	/**
	 * Updates with the room now.
	 *
	 * @param now     the time
	 * @param room    the room, or null (unknown)
	 * @param running whether the load runs (from its own meter)
	 * @return the advice to show
	 */
	public Advice update(Instant now, PhaseRoom room, boolean running) {
		var r = this.raw(room, running, this.shown == Advice.RED ? MARGIN : 0);
		var advice = (Advice) r[0];
		this.fullestPhase = (int) r[1];
		if (advice == Advice.UNKNOWN || this.shown == Advice.UNKNOWN) {
			// no room known: off at once; the first known colour at once
			this.shown = advice;
			this.candidate = null;
		} else if (advice == this.shown) {
			this.candidate = null;
		} else if (advice != this.candidate) {
			this.candidate = advice;
			this.candidateSince = now;
		} else if (Duration.between(this.candidateSince, now).compareTo(this.delay) >= 0) {
			this.shown = advice;
			this.candidate = null;
		}
		this.updateShed(now, room, running);
		return this.shown;
	}

	private void updateShed(Instant now, PhaseRoom room, boolean running) {
		// an overload: a phase above the fuse with nothing left to steer, the battery included
		var overload = false;
		if (room != null && running) {
			for (var p = 0; p < 3; p++) {
				if (this.loadA[p] > 0 && room.steeredA()[p] + room.batteryA()[p] < 0) {
					overload = true;
				}
			}
		}
		if (this.blockMode == BlockMode.ALSO_SHED && overload) {
			if (this.overloadSince == null) {
				this.overloadSince = now;
			}
			if (Duration.between(this.overloadSince, now).compareTo(this.shedDelay) >= 0) {
				this.shed = true;
				this.greenSince = null;
			}
		} else {
			this.overloadSince = null;
		}
		if (this.shed && this.autoResume) {
			if (this.shown == Advice.GREEN) {
				if (this.greenSince == null) {
					this.greenSince = now;
				}
				if (Duration.between(this.greenSince, now).compareTo(this.resumeDelay) >= 0) {
					this.shed = false;
					this.greenSince = null;
				}
			} else {
				this.greenSince = null;
			}
		}
	}

	/**
	 * Block mode: whether the load may run now. A running load is never cut
	 * except by ALSO_SHED; a load that is off may start on green or orange;
	 * with the room unknown it is allowed (the switching device has its own
	 * fallback for a silent EMS).
	 *
	 * @param running whether the load runs
	 * @return true if allowed
	 */
	public boolean allow(boolean running) {
		if (this.blockMode == BlockMode.ADVISE) {
			return true;
		}
		if (this.shed) {
			return false;
		}
		return running || this.shown != Advice.RED;
	}

	/** After a cut with manual resume: allowed again (e.g. from the app). */
	public void reset() {
		this.shed = false;
		this.overloadSince = null;
		this.greenSince = null;
	}

	/**
	 * The fullest phase of the load, 0-2, or -1.
	 *
	 * @return the phase
	 */
	public int fullestPhase() {
		return this.fullestPhase;
	}

	/**
	 * Whether the load was cut.
	 *
	 * @return true if so
	 */
	public boolean shed() {
		return this.shed;
	}
}
