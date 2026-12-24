package io.openems.edge.scheduling.planning.battery;

import io.openems.edge.scheduling.algorithm.StateTransitionFunction;
import io.openems.edge.scheduling.algorithm.StateTransitionResult;

/**
 * The Battery Controller's State-Transition Function. State is SoC as a
 * fraction (0.0-1.0) of {@link BatteryPhysicsConfig#nominalCapacityWh()}.
 *
 * <p>
 * Works entirely in Wh/W internally — matching the real ESS Channels'
 * native units ({@code CAPACITY} is Wh, power Channels are W) and this
 * package's own {@code StateTransitionResult.energyUsedWh}. {@code t} is
 * tracked in seconds (capped at the 900s slot length), converted to hours
 * only where it multiplies a Watt figure into Wh.
 */
public final class BatteryPhysics implements StateTransitionFunction<BatteryMode> {

	public static final double SLOT_DURATION_SECONDS = 900;
	private static final double BOOST_C_RATE_THRESHOLD = 0.5;

	/**
	 * The wear multiplier at an operating C-rate (decided 2026-12-24): 1 up to
	 * 0.5C, then rising linearly to {@code boostMultiplier} at 1C, and on at the
	 * same slope above it. Gradual, not a step at 0.5C: a step made battery
	 * sizes just below and above 0.5C of the inverter behave very differently
	 * (10 kW on 17.5 vs 20 kWh).
	 *
	 * @param cRate           the operating C-rate (power / capacity)
	 * @param boostMultiplier the multiplier at 1C
	 * @return the factor on the degradation cost, at least 1
	 */
	static double wearFactor(double cRate, double boostMultiplier) {
		if (!(cRate > BOOST_C_RATE_THRESHOLD)) {
			return 1;
		}
		return 1 + (boostMultiplier - 1) * (cRate - BOOST_C_RATE_THRESHOLD) / (1 - BOOST_C_RATE_THRESHOLD);
	}

	private final BatteryPhysicsConfig config;
	private final double slotSeconds;

	/**
	 * Creates the physics for one planning cycle, with quarter-hour slots.
	 *
	 * @param config a snapshot of this planning cycle's parameters,
	 *                   including the live-read battery capacity
	 */
	public BatteryPhysics(BatteryPhysicsConfig config) {
		this(config, SLOT_DURATION_SECONDS);
	}

	/**
	 * Creates the physics for one planning cycle.
	 *
	 * @param config      a snapshot of this planning cycle's parameters
	 * @param slotSeconds the slot length, in seconds
	 */
	public BatteryPhysics(BatteryPhysicsConfig config, double slotSeconds) {
		this.config = config;
		this.slotSeconds = slotSeconds;
	}

	/**
	 * One slot of the battery picking up the plan's slack.
	 *
	 * <p>
	 * The budget's sign sets the direction: a positive budget is surplus to
	 * absorb (charge), a negative one shortfall to provide (discharge), its
	 * magnitude the most power to use. Without a set-point the battery
	 * follows that for the whole slot, at the mode's C-rate and within the
	 * mode's SoC band. A set-point is honoured only in the budget's
	 * direction: the battery stops on reaching it, and stays idle if it lies
	 * the other way.
	 *
	 * <p>
	 * GRID_CHARGE and GRID_DISCHARGE (grid trading) don't follow the budget:
	 * they charge to the top or discharge to the bottom of the NORMAL band at
	 * the FORCED C-rates, whatever the residual; idle unless enabled
	 * ({@link BatteryPhysicsConfig#gridCharging()},
	 * {@link BatteryPhysicsConfig#gridDischarge()}).
	 */
	@Override
	public StateTransitionResult apply(double currentSoc, BatteryMode mode, int slot, double availablePowerW,
			Double targetSoc) {
		if (mode == BatteryMode.GRID_CHARGE || mode == BatteryMode.GRID_DISCHARGE) {
			var charging = mode == BatteryMode.GRID_CHARGE;
			if (!this.isEnabled(mode)) {
				return new StateTransitionResult(0, currentSoc);
			}
			var band = this.socBand(mode);
			return this.move(currentSoc, mode, charging, Double.MAX_VALUE, charging ? band.max() : band.min());
		}
		if (availablePowerW == 0) {
			return new StateTransitionResult(0, currentSoc);
		}
		var charging = availablePowerW > 0;
		if (targetSoc != null && (charging ? targetSoc <= currentSoc : targetSoc >= currentSoc)) {
			// Already at the set-point, or it lies against the budget's
			// direction: nothing to do.
			return new StateTransitionResult(0, currentSoc);
		}
		var effectiveMode = targetSoc == null ? withoutSetpoint(mode) : mode;
		return this.move(currentSoc, effectiveMode, charging, Math.abs(availablePowerW), targetSoc);
	}

	// One slot of moving the SoC in one direction: at the mode's C-rate, at
	// most maxPowerW, stopping at the set-point or the mode's band.
	private StateTransitionResult move(double currentSoc, BatteryMode effectiveMode, boolean charging,
			double maxPowerW, Double targetSoc) {
		var cRate = this.cRate(effectiveMode, charging);
		if (cRate == 0) {
			// OFF, or any mode with zero rate in this direction: nothing moves.
			return new StateTransitionResult(0, currentSoc);
		}

		var chargeDirection = charging ? 1 : -1;
		var capacityWh = this.config.nominalCapacityWh();
		var pW = Math.min(maxPowerW, capacityWh * cRate);
		var efficiency = charging ? this.config.chargeEfficiency() : 1 / this.config.dischargeEfficiency();

		var eCurrentWh = currentSoc * capacityWh;

		// Cap how far this mode is allowed to move state at all — its own
		// SoC band, the same physical-limit role as the boiler's T_Max/T_min.
		// Signed, not abs(): if currentSoc is already past the band edge in
		// the direction of travel (e.g. drifted to 85% while in ON, whose
		// NORMAL band caps at 80%), there must be zero room left, not some
		// positive distance back from the wrong side of the edge.
		var band = this.socBand(effectiveMode);
		var bandEdgeWh = (charging ? band.max() : band.min()) * capacityWh;
		var remainingBandRoomWh = Math.max(0, charging ? bandEdgeWh - eCurrentWh : eCurrentWh - bandEdgeWh);

		var tTargetSeconds = targetSoc == null ? this.slotSeconds
				: Math.abs(targetSoc * capacityWh - eCurrentWh) / pW / efficiency * 3600.0;
		var tBandLimitSeconds = remainingBandRoomWh / pW / efficiency * 3600.0;
		var tSeconds = Math.min(Math.min(tTargetSeconds, tBandLimitSeconds), this.slotSeconds);
		var tHours = tSeconds / 3600.0;

		var eChangeWh = tHours * pW * efficiency * chargeDirection;
		var eConsumedWh = tHours * pW * chargeDirection;
		var newSoc = (eCurrentWh + eChangeWh) / capacityWh;

		var degradationRate = this.config.degradationCostEurPerKwh()
				* wearFactor(pW / capacityWh, this.config.degradationCostBoostMultiplier());
		var deviceCostEur = Math.abs(eChangeWh) / 1000.0 * degradationRate;

		return new StateTransitionResult(eConsumedWh, newSoc, deviceCostEur);
	}

	/**
	 * The most power the mode may charge with right now, in W: its C-rate,
	 * or 0 once the SoC has reached the top of its band. For real-time
	 * execution.
	 *
	 * @param mode the mode (FORCED/FORCED_BOOST as without a set-point)
	 * @param soc  the current SoC as a fraction
	 * @return the limit in W, positive
	 */
	public double maxChargeW(BatteryMode mode, double soc) {
		var effectiveMode = withoutSetpoint(mode);
		if (soc >= this.socBand(effectiveMode).max()) {
			return 0;
		}
		return this.config.nominalCapacityWh() * this.cRate(effectiveMode, true);
	}

	/**
	 * The most power the mode may discharge with right now, in W: its C-rate,
	 * or 0 once the SoC has reached the bottom of its band. For real-time
	 * execution.
	 *
	 * @param mode the mode (FORCED/FORCED_BOOST as without a set-point)
	 * @param soc  the current SoC as a fraction
	 * @return the limit in W, positive
	 */
	public double maxDischargeW(BatteryMode mode, double soc) {
		var effectiveMode = withoutSetpoint(mode);
		if (soc <= this.socBand(effectiveMode).min()) {
			return 0;
		}
		return this.config.nominalCapacityWh() * this.cRate(effectiveMode, false);
	}

	/**
	 * Real-time slack following: the ESS power that brings the grid power to
	 * zero, the way OpenEMS's own balancing does, within the given limits.
	 * OpenEMS conventions: ESS power discharge-positive, grid power
	 * import-positive.
	 *
	 * @param essActivePowerW  the ESS's current power
	 * @param gridActivePowerW the current grid power
	 * @param maxChargeW       the charge limit, positive
	 * @param maxDischargeW    the discharge limit, positive
	 * @return the ESS power to command, discharge-positive
	 */
	public static int followResidualW(int essActivePowerW, int gridActivePowerW, double maxChargeW,
			double maxDischargeW) {
		var targetW = (double) essActivePowerW + gridActivePowerW;
		return (int) Math.round(Math.max(-maxChargeW, Math.min(maxDischargeW, targetW)));
	}

	/**
	 * Whether a mode can be used with this configuration: the grid trading
	 * modes only when enabled.
	 *
	 * @param mode the mode
	 * @return true if it is enabled
	 */
	public boolean isEnabled(BatteryMode mode) {
		return switch (mode) {
		case GRID_CHARGE -> this.config.gridCharging();
		case GRID_DISCHARGE -> this.config.gridDischarge();
		default -> true;
		};
	}

	private static BatteryMode withoutSetpoint(BatteryMode mode) {
		return switch (mode) {
		case FORCED -> BatteryMode.ON;
		case FORCED_BOOST -> BatteryMode.BOOST;
		default -> mode;
		};
	}

	private double cRate(BatteryMode mode, boolean charging) {
		return switch (mode) {
		case OFF -> 0;
		case ON -> charging ? this.config.cRateOnCharge() : this.config.cRateOnDischarge();
		case BOOST -> charging ? this.config.cRateBoostCharge() : this.config.cRateBoostDischarge();
		case FORCED -> charging ? this.config.cRateForcedCharge() : this.config.cRateForcedDischarge();
		case FORCED_BOOST ->
			charging ? this.config.cRateForcedBoostCharge() : this.config.cRateForcedBoostDischarge();
		case GRID_CHARGE -> charging ? this.config.cRateForcedCharge() : 0;
		case GRID_DISCHARGE -> charging ? 0 : this.config.cRateForcedDischarge();
		};
	}

	private SocBand socBand(BatteryMode mode) {
		return switch (mode) {
		case OFF, ON, FORCED, GRID_CHARGE, GRID_DISCHARGE -> new SocBand(this.config.socMinNormal(), this.config.socMaxNormal());
		case BOOST, FORCED_BOOST -> new SocBand(this.config.socMinSafe(), this.config.socMaxSafe());
		};
	}

	private record SocBand(double min, double max) {
	}
}
