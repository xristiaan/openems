package io.openems.edge.controller.ev;

import java.time.Duration;
import java.time.Instant;

import io.openems.edge.scheduling.planning.ev.EvCurrent;
import io.openems.edge.scheduling.planning.ev.EvMode;
import io.openems.edge.scheduling.planning.ev.EvPhysicsConfig;

/**
 * What the EV-Charging Controller sends the charger each cycle (spec,
 * 2027-01-01): the mode's current under the phase guard's cap
 * ({@link EvCurrent}, the same as the simulator), a pause below the minimum
 * current with a resume delay, and for a charger that allows a current change
 * only now and then (Zaptec: once per 15 minutes) the current fixed per slot:
 * within the slot a lower cap is a pause, the current follows at the next
 * slot. Plain Java, so it is tested without OpenEMS.
 */
final class EvExecution {

	/**
	 * What to send.
	 *
	 * @param charging charging (true) or paused
	 * @param currentA the current per phase to set, in A (also sent with a
	 *                 pause, so the charger keeps its current)
	 * @param paused   paused for lack of room (by the guard)
	 */
	record Command(boolean charging, double currentA, boolean paused) {
	}

	private final EvPhysicsConfig config;
	private final EvCurrent.Resume resume;
	private long slot = Long.MIN_VALUE;
	private double slotCurrentA;

	EvExecution(EvPhysicsConfig config, Duration resumeDelay) {
		this.config = config;
		this.resume = new EvCurrent.Resume(resumeDelay);
	}

	/**
	 * The command for now.
	 *
	 * @param now         the time
	 * @param slotSeconds the slot length
	 * @param mode        the planned mode (OFF when not plugged in or no plan)
	 * @param budgetW     the planned power, in W
	 * @param capW        the guard's cap, in W
	 * @param slowCharger whether the charger allows a current change only
	 *                    now and then
	 * @return the command
	 */
	Command next(Instant now, long slotSeconds, EvMode mode, double budgetW, double capW, boolean slowCharger) {
		var wanted = EvCurrent.currentA(this.config, mode, budgetW, Double.MAX_VALUE);
		var capped = EvCurrent.currentA(this.config, mode, budgetW, capW);
		var a = this.resume.apply(now, wanted, capped);
		var paused = this.resume.paused();
		if (!slowCharger) {
			if (a > 0) {
				this.slotCurrentA = a;
			}
			return new Command(a > 0, this.lastOr(a), paused);
		}
		var slot = Math.floorDiv(now.getEpochSecond(), slotSeconds);
		if (slot != this.slot && a > 0) {
			this.slot = slot;
			this.slotCurrentA = a;
		}
		if (a <= 0) {
			return new Command(false, this.lastOr(a), paused);
		}
		if (a < this.slotCurrentA) {
			// the cap fell below the slot's current, which cannot change now: a pause
			return new Command(false, this.slotCurrentA, true);
		}
		return new Command(true, this.slotCurrentA, false);
	}

	private double lastOr(double a) {
		return this.slotCurrentA > 0 ? this.slotCurrentA : Math.max(a, this.config.minCurrentA());
	}
}
