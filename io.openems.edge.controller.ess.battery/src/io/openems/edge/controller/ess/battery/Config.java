package io.openems.edge.controller.ess.battery;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "Controller Ess Battery", //
		description = "Plan-able Controller for a battery energy storage system — day-ahead DP planning "
				+ "against Modes Off/On/Boost/Forced/Forced-Boost, each with its own SoC band and C-rate.")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Unique ID of this Component")
	String id() default "ctrlEssBattery0";

	@AttributeDefinition(name = "Alias", description = "Human-readable name of this Component; defaults to Component-ID")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Is this Component enabled?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Ess-ID", description = "ID of the ManagedSymmetricEss to plan.")
	String ess_id();

	@AttributeDefinition(name = "SoC Min Normal", description = "Lower bound of the NORMAL SoC band (fraction, 0-1), used by On/Forced.")
	double socMinNormal() default 0.10;

	@AttributeDefinition(name = "SoC Max Normal", description = "Upper bound of the NORMAL SoC band (fraction, 0-1), used by On/Forced.")
	double socMaxNormal() default 0.90;

	@AttributeDefinition(name = "SoC Min Safe", description = "Lower bound of the physically-safe SoC band (fraction, 0-1), used by Boost/Forced-Boost.")
	double socMinSafe() default 0.05;

	@AttributeDefinition(name = "SoC Max Safe", description = "Upper bound of the physically-safe SoC band (fraction, 0-1), used by Boost/Forced-Boost.")
	double socMaxSafe() default 0.95;

	@AttributeDefinition(name = "On C-rate, Charge", description = "ON mode's charge C-rate (1/h).")
	double cRateOnCharge() default 0.5;

	@AttributeDefinition(name = "On C-rate, Discharge", description = "ON mode's discharge C-rate (1/h).")
	double cRateOnDischarge() default 0.5;

	@AttributeDefinition(name = "Boost C-rate, Charge", description = "BOOST mode's charge C-rate (1/h).")
	double cRateBoostCharge() default 0.5;

	@AttributeDefinition(name = "Boost C-rate, Discharge", description = "BOOST mode's discharge C-rate (1/h).")
	double cRateBoostDischarge() default 0.5;

	@AttributeDefinition(name = "Forced C-rate, Charge", description = "FORCED mode's charge C-rate (1/h).")
	double cRateForcedCharge() default 0.5;

	@AttributeDefinition(name = "Forced C-rate, Discharge", description = "FORCED mode's discharge C-rate (1/h).")
	double cRateForcedDischarge() default 0.5;

	@AttributeDefinition(name = "Forced Boost C-rate, Charge", description = "FORCED_BOOST mode's charge C-rate (1/h).")
	double cRateForcedBoostCharge() default 0.5;

	@AttributeDefinition(name = "Forced Boost C-rate, Discharge", description = "FORCED_BOOST mode's discharge C-rate (1/h).")
	double cRateForcedBoostDischarge() default 1.0;

	@AttributeDefinition(name = "Charge efficiency", description = "Round-trip charge efficiency (0-1).")
	double chargeEfficiency() default 0.95;

	@AttributeDefinition(name = "Discharge efficiency", description = "Round-trip discharge efficiency (0-1).")
	double dischargeEfficiency() default 0.95;

	@AttributeDefinition(name = "Degradation cost", description = "c_deg: cost of battery degradation from cycling, in Euro per kWh moved, charged in both directions (a round trip costs twice this).")
	double degradationCostEurPerKwh() default 0.03;

	@AttributeDefinition(name = "Degradation cost, boost multiplier", description = "c_deg_boost: the degradation cost multiplier at 1C; from 0.5C the multiplier rises linearly from 1 to this value at 1C.")
	double degradationCostBoostMultiplier() default 2.0;

	@AttributeDefinition(name = "Grid charging", description = "Grid trading: the planner may use GRID_CHARGE, charging from the grid to the top of the NORMAL band when prices make it worth it, independent of the site's surplus.")
	boolean gridCharging() default true;

	@AttributeDefinition(name = "Grid discharge", description = "Grid trading: the planner may use GRID_DISCHARGE, discharging to the bottom of the NORMAL band into the grid when prices make it worth it. Off where the contract or the grid operator doesn't allow feed-in from the battery, or it doesn't pay (feed-in costs).")
	boolean gridDischarge() default true;

	@AttributeDefinition(name = "Deviation cost", description = "Cost of 1 kWh outside the NORMAL band for one hour, in Euro per kWh per hour; scaled by the slot length (0.20 per hour = 0.05 per quarter).")
	double deviationCostEurPerKwhH() default 0.20;

	@AttributeDefinition(name = "Deadline missed cost", description = "Cost of 1 kWh of deviation from the target AT a deadline slot, in Euro per kWh. Not yet given a considered default upstream — review before relying on it.")
	double deadlineMissedCostEurPerKwh() default 1.0;

	@AttributeDefinition(name = "End-of-horizon value factor", description = "Energy still stored at the end of the plan is valued at the plan's average buy price times this factor, minus discharge losses and degradation, since it will save buying energy later. 0: stored energy is worth nothing after the plan.")
	double endOfHorizonValueFactor() default 1.0;

	@AttributeDefinition(name = "Peak reserve", description = "kWh at the bottom of the NORMAL band kept for peak shaving: the planning and the normal steering stay above it; only the central phase guard discharges it when a phase is above its fuse, and it is refilled as soon as there is room again (within the guard's cap, at any price). 0: none.")
	double peakReserveKwh() default 0;

	@AttributeDefinition(name = "Phases", description = "The phases the battery inverter is connected on, for the central phase guard: L1L2L3 (three-phase, evenly) or one phase (L1, L2 or L3).")
	String phases() default "L1L2L3";

	@AttributeDefinition(name = "Ess target filter", description = "This is auto-generated by 'Ess-ID'.")
	String ess_target() default "(enabled=true)";

	String webconsole_configurationFactory_nameHint() default "Controller Ess Battery [{id}]";

}
