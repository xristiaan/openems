package io.openems.edge.scheduling.planning.ev;

/**
 * The EV-Charging Controller's Operation Modes (SG-Ready names), per the
 * EV-Charging Controller specification.
 */
public enum EvMode {
	/** Charging paused; the car stays plugged in. */
	OFF,
	/**
	 * Charge at the planned power (the budget, at most the maximum) until the
	 * target.
	 */
	ON,
	/** Charge at the maximum current, beyond the target to the car's limit. */
	BOOST,
	/**
	 * Charge now at the maximum current until the target, whatever the price:
	 * a user's "charge now". Never chosen by the planner.
	 */
	FORCED;
}
