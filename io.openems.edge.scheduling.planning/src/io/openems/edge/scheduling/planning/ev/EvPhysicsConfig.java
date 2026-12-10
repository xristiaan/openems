package io.openems.edge.scheduling.planning.ev;

/**
 * The EV-Charging Controller's physical parameters: the charger and the car.
 *
 * @param capacityWh        the car battery's usable capacity, in Wh
 * @param phases            the phases charged on (1 or 3)
 * @param minCurrentA       the minimum charge current per phase, in A;
 *                              below it the car doesn't charge at all
 * @param maxCurrentA       the maximum charge current per phase, in A (the
 *                              lowest of charger, cable, car and fuse)
 * @param voltageV          the phase voltage, in V
 * @param chargeEfficiency  the share of the grid power that ends up in the
 *                              battery (0-1)
 * @param chargeLimitSoc    the car's own charge limit, as a fraction
 * @param taperSoc          above this SoC the car charges slower, down to
 *                              20 % of the maximum at 100 %
 */
public record EvPhysicsConfig(double capacityWh, int phases, double minCurrentA, double maxCurrentA,
		double voltageV, double chargeEfficiency, double chargeLimitSoc, double taperSoc) {

	/**
	 * The lowest power the car charges with, in W.
	 *
	 * @return the power
	 */
	public double minPowerW() {
		return this.phases * this.voltageV * this.minCurrentA;
	}

	/**
	 * The highest power the charger delivers, in W.
	 *
	 * @return the power
	 */
	public double maxPowerW() {
		return this.phases * this.voltageV * this.maxCurrentA;
	}
}
