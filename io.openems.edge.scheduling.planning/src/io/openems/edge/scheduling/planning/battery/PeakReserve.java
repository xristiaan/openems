package io.openems.edge.scheduling.planning.battery;

/**
 * A battery's peak reserve (agreed with the user 2027-01-01), shared by the
 * Battery Controller and the simulator: the bottom {@code reserveKwh} of the
 * normal band is kept for peak shaving. The planning and the normal steering
 * see a normal band raised by the reserve, so they never use it; only the
 * phase guard does, when a phase is above its fuse, down to the original
 * bottom of the band. As soon as there is room again the reserve is filled
 * again, within the room the guard leaves, at any price.
 *
 * @param reserveKwh the reserve, in kWh (0: none)
 */
public record PeakReserve(double reserveKwh) {

	/** No reserve. */
	public static final PeakReserve NONE = new PeakReserve(0);

	/**
	 * Whether there is a reserve.
	 *
	 * @return true with a reserve above 0
	 */
	public boolean active() {
		return this.reserveKwh > 0;
	}

	/**
	 * The physics the planning and the normal steering use: the normal band's
	 * bottom raised by the reserve (at most to its top).
	 *
	 * @param c the battery's physics
	 * @return the physics with the reserve kept
	 */
	public BatteryPhysicsConfig planned(BatteryPhysicsConfig c) {
		if (!this.active() || c.nominalCapacityWh() <= 0) {
			return c;
		}
		var min = Math.min(c.socMaxNormal(), c.socMinNormal() + this.reserveKwh * 1000 / c.nominalCapacityWh());
		return new BatteryPhysicsConfig(c.nominalCapacityWh(), min, c.socMaxNormal(), c.socMinSafe(), c.socMaxSafe(),
				c.cRateOnCharge(), c.cRateOnDischarge(), c.cRateBoostCharge(), c.cRateBoostDischarge(),
				c.cRateForcedCharge(), c.cRateForcedDischarge(), c.cRateForcedBoostCharge(), c.cRateForcedBoostDischarge(),
				c.chargeEfficiency(), c.dischargeEfficiency(), c.degradationCostEurPerKwh(),
				c.degradationCostBoostMultiplier(), c.gridCharging(), c.gridDischarge());
	}

	/**
	 * The most the reserve may deliver now (grid side): down to the original
	 * bottom of the normal band, at the boost C-rate.
	 *
	 * @param c     the battery's physics (without the reserve)
	 * @param soc   the state of charge, 0-1
	 * @param hours the time it must last, in hours (a slot)
	 * @return the power in W, at least 0
	 */
	public double maxShaveW(BatteryPhysicsConfig c, double soc, double hours) {
		if (!this.active()) {
			return 0;
		}
		var energyWh = Math.max(0, soc - c.socMinNormal()) * c.nominalCapacityWh() * c.dischargeEfficiency();
		return Math.min(c.cRateBoostDischarge() * c.nominalCapacityWh(), energyWh / hours);
	}

	/**
	 * The power to refill the reserve with now (grid side): what is missing up
	 * to the raised bottom, at the normal charge C-rate.
	 *
	 * @param c     the battery's physics (without the reserve)
	 * @param soc   the state of charge, 0-1
	 * @param hours the time it may take, in hours (a slot)
	 * @return the power in W, at least 0
	 */
	public double refillW(BatteryPhysicsConfig c, double soc, double hours) {
		if (!this.active()) {
			return 0;
		}
		var missingWh = Math.max(0, this.planned(c).socMinNormal() - soc) * c.nominalCapacityWh() / c.chargeEfficiency();
		return Math.min(c.cRateOnCharge() * c.nominalCapacityWh(), missingWh / hours);
	}

	/**
	 * The state of charge after a power outside the battery's own steering
	 * (shaving or refilling) over some time.
	 *
	 * @param c      the battery's physics
	 * @param soc    the state of charge, 0-1
	 * @param powerW the power at the grid side, charge-positive
	 * @param hours  the time, in hours
	 * @return the new state of charge
	 */
	public static double socAfter(BatteryPhysicsConfig c, double soc, double powerW, double hours) {
		var wh = powerW * hours;
		var stored = wh > 0 ? wh * c.chargeEfficiency() : wh / c.dischargeEfficiency();
		return soc + stored / c.nominalCapacityWh();
	}
}
