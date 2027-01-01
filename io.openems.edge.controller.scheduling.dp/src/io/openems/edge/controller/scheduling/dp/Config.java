package io.openems.edge.controller.scheduling.dp;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "Controller Scheduling Dp", //
		description = "The DP (Dynamic Programming) Controller: allocates power budget to every "
				+ "registered Plan-able Controller via iterative Least-Slack-Time/Tier-1-Tier-2 "
				+ "water-filling, then commits each resource's resulting plan.")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Unique ID of this Component")
	String id() default "ctrlSchedulingDp0";

	@AttributeDefinition(name = "Alias", description = "Human-readable name of this Component; defaults to Component-ID")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Is this Component enabled?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Grid capacity", description = "The installation's max grid import capacity, in watts (e.g. 3x25A at 230V ~= 17250W).")
	double gridCapacityW() default 17_250;

	@AttributeDefinition(name = "Grid export capacity", description = "The installation's max grid export (feed-in) capacity, in watts. Producing resources (PV) are only curtailed by the arbitration when net production would exceed this.")
	double gridExportCapacityW() default 17_250;

	@AttributeDefinition(name = "Base load", description = "Fallback for the usage not planned individually (lights, computers, etc.), in watts, spread evenly over the phases: used for a slot without history. Otherwise the forecast is the average of the same quarter on the previous days of the site's measured consumption, total and per phase, the same as the simulator.")
	double baseLoadW() default 500;

	@AttributeDefinition(name = "Load forecast days", description = "The previous days averaged for the base load forecast (0: always the flat base load). Needs a Timedata service (rrd4j) recording _sum.")
	int loadForecastDays() default 7;

	@AttributeDefinition(name = "Planning horizon", description = "Number of 15-minute slots to plan ahead — 92, the guaranteed-minimum slot count accounting for a short DST day, not 96.")
	int planningHorizonSlots() default 92;

	@AttributeDefinition(name = "Fallback energy price", description = "Flat price used, in Euro/kWh, when no TimeOfUseTariff is available.")
	double fallbackPriceEurPerKwh() default 0.30;

	@AttributeDefinition(name = "Max rounds", description = "n: the maximum number of Least-Slack-Time/water-filling rounds per re-plan.")
	int maxRounds() default 4;

	@AttributeDefinition(name = "Convergence threshold", description = "y: stop iterating once no resource's allocated budget changes by more than this fraction (e.g. 0.05 = 5%) between rounds.")
	double convergenceThresholdFraction() default 0.05;

	@AttributeDefinition(name = "Phase guard", description = "Keep every phase of the grid connection below its fuse (grid capacity / 3) while a slot runs: every cycle the resources that can be capped (the battery) get the room left on their phases, from the grid meter per phase. Needs a grid meter with power per phase (P1 dongle or energy meter); without one only the planning limits. Put this Controller before the resources in the Scheduler.")
	boolean phaseGuard() default true;

	@AttributeDefinition(name = "Grid meter ID", description = "The grid meter read per phase by the phase guard.")
	String meter_id() default "meter0";

	@AttributeDefinition(name = "Log plan", description = "Log the whole plan after every re-plan: per slot the price, each resource's mode, power and state, and the resulting grid power. For testing; verbose.")
	boolean logPlan() default false;

	String webconsole_configurationFactory_nameHint() default "Controller Scheduling Dp [{id}]";

}
