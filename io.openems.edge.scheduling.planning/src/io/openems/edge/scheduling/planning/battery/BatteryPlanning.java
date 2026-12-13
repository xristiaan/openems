package io.openems.edge.scheduling.planning.battery;

import java.util.Collections;
import java.util.List;

import io.openems.edge.scheduling.algorithm.ExecutionPlan;
import io.openems.edge.scheduling.algorithm.ExecutionPlanCalculator;
import io.openems.edge.scheduling.algorithm.PlanTableBuilder;
import io.openems.edge.scheduling.algorithm.PlanableResourceModel;
import io.openems.edge.scheduling.algorithm.SlotTarget;
import io.openems.edge.scheduling.algorithm.StateBuckets;
import io.openems.edge.scheduling.algorithm.TargetSetpointResolver;
import io.openems.edge.scheduling.algorithm.TerminalValue;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;

/**
 * The Battery's planning, plain Java: from the slots, the battery's
 * parameters and its current state to an execution plan and the summary the
 * DP arbitration works with. The Battery Controller on the Pi reads the state
 * from its ESS and calls this; the simulator calls it with simulated state.
 */
public final class BatteryPlanning {

	private static final StateBuckets SOC_BUCKETS = new StateBuckets(0.0, 1.0, 0.02);

	/**
	 * The battery's planning parameters (everything but its current state).
	 *
	 * @param physics                 the physical parameters
	 * @param deviationCostEurPerKwhH the cost of a kWh outside the NORMAL band
	 *                                    for an hour (scaled by the slot length)
	 * @param endOfHorizonValueFactor the value of a stored kWh at the end of the
	 *                                    plan, as a factor of the plan's average
	 *                                    buy price; 0 makes it worthless
	 */
	public record Settings(BatteryPhysicsConfig physics, double deviationCostEurPerKwhH,
			double endOfHorizonValueFactor) {
	}

	/**
	 * A plan.
	 *
	 * @param plan    the execution plan, one planned slot per time slot
	 * @param summary the summary for the DP arbitration
	 */
	public record Result(ExecutionPlan<BatteryMode> plan, PlanSummary summary) {
	}

	private BatteryPlanning() {
	}

	/**
	 * Plans the battery over the given slots.
	 *
	 * @param slots         the slots, with their budget and prices
	 * @param settings      the battery's parameters
	 * @param currentSoc    the current SoC as a fraction (0-1)
	 * @param setpointSoc   the optional external set-point as a fraction, or
	 *                          null
	 * @param priorMode     the mode of the previous slot
	 * @param lockRemaining the slots the prior mode is still locked for
	 * @return the plan
	 */
	public static Result plan(List<TimeSlot> slots, Settings settings, double currentSoc, Double setpointSoc,
			BatteryMode priorMode, int lockRemaining) {
		var physicsConfig = settings.physics();
		// A uniform comfort band every slot: the battery has no schedule or
		// deadline of its own.
		var target = new SlotTarget(physicsConfig.socMinNormal(), physicsConfig.socMaxNormal(),
				settings.deviationCostEurPerKwhH() * TimeSlot.durationHours(slots));
		var targets = Collections.nCopies(slots.size(), target);

		var model = buildModel(slots, settings, setpointSoc);
		var table = PlanTableBuilder.build(model, slots, targets);
		var plan = ExecutionPlanCalculator.walk(table, slots, targets, currentSoc, priorMode, lockRemaining);

		var slotHours = TimeSlot.durationHours(slots);
		var slotCount = plan.slots().size();
		var powerPerSlotW = new double[slotCount];
		var costPerSlotEur = new double[slotCount];
		var modePerSlot = new String[slotCount];
		var socPerSlot = new double[slotCount];
		for (var i = 0; i < slotCount; i++) {
			var plannedSlot = plan.slots().get(i);
			powerPerSlotW[i] = plannedSlot.energyUsedWh() / slotHours;
			costPerSlotEur[i] = plannedSlot.costEur();
			modePerSlot[i] = plannedSlot.mode().name();
			socPerSlot[i] = plannedSlot.endState();
		}
		return new Result(plan, new PlanSummary(powerPerSlotW, costPerSlotEur, modePerSlot, socPerSlot));
	}

	private static PlanableResourceModel<BatteryMode> buildModel(List<TimeSlot> slots, Settings settings,
			Double setpointSoc) {
		TargetSetpointResolver<BatteryMode> targetSetpointResolver = (mode, slot) -> resolveTarget(mode,
				setpointSoc);

		var physicsConfig = settings.physics();
		var valueEurPerKwh = storedEnergyValueEurPerKwh(slots, settings.endOfHorizonValueFactor(),
				physicsConfig.dischargeEfficiency(), physicsConfig.degradationCostEurPerKwh());
		var capacityKwh = physicsConfig.nominalCapacityWh() / 1000.0;
		TerminalValue terminalValue = endSoc -> endSoc * capacityKwh * valueEurPerKwh;

		var physics = new BatteryPhysics(physicsConfig, TimeSlot.durationHours(slots) * 3600);
		var modes = java.util.Arrays.stream(BatteryMode.values()).filter(physics::isEnabled)
				.toArray(BatteryMode[]::new);
		return new PlanableResourceModel<>(modes, SOC_BUCKETS, new BatteryModeSwitchingMatrix(), physics,
				targetSetpointResolver, terminalValue);
	}

	/**
	 * What a kWh still stored at the end of the plan is worth: it will save
	 * buying energy later, at a price estimated as the plan's average buy
	 * price times {@code factor}, less what discharging it loses and wears.
	 *
	 * @param slots                    the plan's slots
	 * @param factor                   the end-of-horizon value factor; 0
	 *                                     makes stored energy worthless
	 * @param dischargeEfficiency      the discharge efficiency (0-1)
	 * @param degradationCostEurPerKwh the degradation cost per kWh moved
	 * @return the value in Euro per stored kWh, at least 0
	 */
	static double storedEnergyValueEurPerKwh(List<TimeSlot> slots, double factor, double dischargeEfficiency,
			double degradationCostEurPerKwh) {
		if (slots.isEmpty() || factor <= 0) {
			return 0;
		}
		var averageBuy = slots.stream().mapToDouble(TimeSlot::buyPriceEurPerKwh).average().getAsDouble();
		return Math.max(0, factor * averageBuy * dischargeEfficiency - degradationCostEurPerKwh);
	}

	/**
	 * Resolves the set-point a mode's physics honours: the external set-point
	 * if one is given (optional in every mode, including ON), never in OFF.
	 * There is no default target: without a set-point the battery just picks
	 * up the plan's slack, in the direction of its budget (see
	 * {@link BatteryPhysics#apply}).
	 *
	 * @param mode        the candidate mode
	 * @param setpointSoc the external set-point as a fraction, or null
	 * @return the set-point SoC fraction, or null
	 */
	static Double resolveTarget(BatteryMode mode, Double setpointSoc) {
		return switch (mode) {
		case OFF, GRID_CHARGE, GRID_DISCHARGE -> null;
		default -> setpointSoc;
		};
	}
}
