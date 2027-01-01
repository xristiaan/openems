package io.openems.edge.scheduling.planning.ev;

import java.time.Duration;
import java.time.Instant;

/**
 * The charging current, shared by the EV-Charging Controller and the
 * simulator (2027-01-01): the mode's current (OFF 0, ON the budget, BOOST and
 * FORCED the maximum), never above the phase guard's cap (in every mode: the
 * main fuse goes before "charge now"), rounded down to whole amperes; below
 * the minimum current a car does not charge, so 0 (a pause).
 */
public final class EvCurrent {

	private EvCurrent() {
	}

	/**
	 * The current per phase.
	 *
	 * @param c       the charger and car
	 * @param mode    the mode
	 * @param budgetW the planned power (ON), in W
	 * @param capW    the guard's cap, in W ({@link Double#MAX_VALUE}: none)
	 * @return the current in A: 0 or between the minimum and the maximum
	 */
	public static double currentA(EvPhysicsConfig c, EvMode mode, double budgetW, double capW) {
		var perAmpere = c.phases() * c.voltageV();
		var a = switch (mode) {
		case OFF -> 0.0;
		case ON -> Math.min(Math.max(0, budgetW), c.maxPowerW()) / perAmpere;
		case BOOST, FORCED -> c.maxCurrentA();
		};
		a = Math.min(a, Math.max(0, capW) / perAmpere);
		a = Math.min(Math.floor(a + 1e-9), c.maxCurrentA());
		return a < c.minCurrentA() - 1e-9 ? 0 : a;
	}

	/**
	 * The power of a current, in W.
	 *
	 * @param c        the charger and car
	 * @param currentA the current per phase, in A
	 * @return the power
	 */
	public static double powerW(EvPhysicsConfig c, double currentA) {
		return currentA * c.phases() * c.voltageV();
	}

	/**
	 * After a pause for lack of room, charging resumes only when the room has
	 * been enough for the minimum current for the resume delay, so the car is
	 * not switched on and off.
	 */
	public static final class Resume {

		private final Duration delay;
		private boolean paused;
		private Instant roomSince;

		/**
		 * Creates it.
		 *
		 * @param delay the resume delay
		 */
		public Resume(Duration delay) {
			this.delay = delay;
		}

		/**
		 * The current to charge with now.
		 *
		 * @param now      the time
		 * @param wantedA  the mode's current without the cap (0: the mode is OFF)
		 * @param cappedA  the current with the guard's cap
		 * @return the current in A
		 */
		public double apply(Instant now, double wantedA, double cappedA) {
			if (wantedA <= 0) {
				this.paused = false;
				this.roomSince = null;
				return 0;
			}
			if (cappedA <= 0) {
				this.paused = true;
				this.roomSince = null;
				return 0;
			}
			if (!this.paused) {
				return cappedA;
			}
			if (this.roomSince == null) {
				this.roomSince = now;
			}
			if (Duration.between(this.roomSince, now).compareTo(this.delay) < 0) {
				return 0;
			}
			this.paused = false;
			this.roomSince = null;
			return cappedA;
		}

		/**
		 * Whether it is paused for lack of room.
		 *
		 * @return true if so
		 */
		public boolean paused() {
			return this.paused;
		}
	}
}
