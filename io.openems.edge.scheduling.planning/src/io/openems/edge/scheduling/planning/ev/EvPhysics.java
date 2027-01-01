package io.openems.edge.scheduling.planning.ev;

import io.openems.edge.scheduling.algorithm.StateTransitionFunction;
import io.openems.edge.scheduling.algorithm.StateTransitionResult;

/**
 * The EV-Charging Controller's State-Transition Function. State is the car's
 * SoC as a fraction of {@link EvPhysicsConfig#capacityWh()}. The car charges
 * only while plugged in: from slot 0 (it is plugged in when planning) until
 * the departure slot; from then on nothing moves. ON and FORCED stop at the
 * target; BOOST charges on to the car's charge limit.
 */
public final class EvPhysics implements StateTransitionFunction<EvMode> {

	/** The slot length, in seconds. */
	public static final double SLOT_DURATION_SECONDS = 900;
	private static final double TAPER_END_FRACTION = 0.2;

	private final EvPhysicsConfig config;
	private final int departureSlot;
	private final double slotSeconds;

	/**
	 * Creates the physics for one planning cycle.
	 *
	 * @param config        the parameters
	 * @param departureSlot the first slot the car is gone, or
	 *                          {@link Integer#MAX_VALUE} if it stays
	 */
	public EvPhysics(EvPhysicsConfig config, int departureSlot) {
		this(config, departureSlot, SLOT_DURATION_SECONDS);
	}

	/**
	 * Creates the physics for one planning cycle.
	 *
	 * @param config        the parameters
	 * @param departureSlot the first slot the car is gone, or
	 *                          {@link Integer#MAX_VALUE} if it stays
	 * @param slotSeconds   the slot length, in seconds
	 */
	public EvPhysics(EvPhysicsConfig config, int departureSlot, double slotSeconds) {
		this.config = config;
		this.departureSlot = departureSlot;
		this.slotSeconds = slotSeconds;
	}

	/**
	 * The most the car takes at this SoC, in W: the maximum, tapering above the
	 * taper SoC.
	 *
	 * @param soc the SoC
	 * @return the power
	 */
	public double maxPowerAtW(double soc) {
		var c = this.config;
		if (soc <= c.taperSoc() || c.taperSoc() >= 1) {
			return c.maxPowerW();
		}
		var x = Math.min(1, (soc - c.taperSoc()) / (1 - c.taperSoc()));
		return c.maxPowerW() * (1 - (1 - TAPER_END_FRACTION) * x);
	}

	/**
	 * The power the charger is set to in a mode, before the car's own limits:
	 * OFF 0, ON the budget (rounded down to whole amperes, at most the
	 * maximum), BOOST and FORCED the maximum. Below the minimum: 0.
	 *
	 * @param mode            the mode
	 * @param availablePowerW the budget, in W
	 * @return the power, in W
	 */
	public double commandedPowerW(EvMode mode, double availablePowerW) {
		return this.commandedPowerW(mode, availablePowerW, Double.MAX_VALUE);
	}

	/**
	 * As {@link #commandedPowerW(EvMode, double)}, never above the phase
	 * guard's cap ({@link EvCurrent}, shared with the controller).
	 *
	 * @param mode            the mode
	 * @param availablePowerW the budget, in W
	 * @param capW            the cap, in W
	 * @return the power, in W
	 */
	public double commandedPowerW(EvMode mode, double availablePowerW, double capW) {
		return EvCurrent.powerW(this.config, EvCurrent.currentA(this.config, mode, availablePowerW, capW));
	}

	@Override
	public StateTransitionResult apply(double currentSoc, EvMode mode, int slot, double availablePowerW,
			Double targetSoc) {
		return this.apply(currentSoc, mode, slot, availablePowerW, targetSoc, Double.MAX_VALUE);
	}

	/**
	 * As {@link #apply(double, EvMode, int, double, Double)}, with the phase
	 * guard's cap (in every mode).
	 *
	 * @param currentSoc      the SoC
	 * @param mode            the mode
	 * @param slot            the slot
	 * @param availablePowerW the budget, in W
	 * @param targetSoc       the target, or null
	 * @param capW            the cap, in W
	 * @return the result
	 */
	public StateTransitionResult apply(double currentSoc, EvMode mode, int slot, double availablePowerW,
			Double targetSoc, double capW) {
		if (slot >= this.departureSlot) {
			return new StateTransitionResult(0, currentSoc);
		}
		var c = this.config;
		var p = Math.min(this.commandedPowerW(mode, availablePowerW, capW), this.maxPowerAtW(currentSoc));
		if (p <= 0) {
			return new StateTransitionResult(0, currentSoc);
		}
		// ON and FORCED stop at the target (the controller pauses there);
		// BOOST goes on to the car's own limit: charging beyond the target.
		var limit = mode != EvMode.BOOST && targetSoc != null ? Math.min(targetSoc, c.chargeLimitSoc())
				: c.chargeLimitSoc();
		var roomWh = Math.max(0, (limit - currentSoc) * c.capacityWh());
		var storedWh = Math.min(p * this.slotSeconds / 3600.0 * c.chargeEfficiency(), roomWh);
		return new StateTransitionResult(storedWh / c.chargeEfficiency(), currentSoc + storedWh / c.capacityWh());
	}
}
