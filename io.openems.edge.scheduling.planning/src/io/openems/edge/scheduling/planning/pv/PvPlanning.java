package io.openems.edge.scheduling.planning.pv;

import java.util.Collections;
import java.util.List;

import io.openems.edge.scheduling.algorithm.ExecutionPlan;
import io.openems.edge.scheduling.algorithm.ExecutionPlanCalculator;
import io.openems.edge.scheduling.algorithm.PlanTableBuilder;
import io.openems.edge.scheduling.algorithm.PlanableResourceModel;
import io.openems.edge.scheduling.algorithm.SlotTarget;
import io.openems.edge.scheduling.algorithm.StateBuckets;
import io.openems.edge.scheduling.algorithm.TargetSetpointResolver;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;

/**
 * PV's planning, plain Java: from the slots, the inverter's parameters and
 * the forecast to an execution plan (curtail or not, per slot) and the
 * summary the DP arbitration works with. The PV Controller on the Pi reads
 * the forecast and set-point and calls this; the simulator does the same with
 * recorded data.
 */
public final class PvPlanning {

	// Stateless: one bucket is enough — the next slot never depends on this
	// slot's output.
	private static final StateBuckets STATELESS = new StateBuckets(0, 0, 1);

	// Candidate order breaks cost ties: with nothing to gain either way
	// (e.g. no production at night), prefer not curtailing.
	private static final PvMode[] MODES_IN_PREFERENCE_ORDER = { PvMode.ON, PvMode.BOOST, PvMode.FORCED,
			PvMode.OFF };

	/** Below this gap a budget counts as "not binding", in W. */
	private static final double BUDGET_BINDING_TOLERANCE_W = 1;

	/**
	 * A plan.
	 *
	 * @param plan    the execution plan, one planned slot per time slot
	 * @param physics the physics the plan was made with (needed to execute it)
	 * @param summary the summary for the DP arbitration
	 */
	public record Result(ExecutionPlan<PvMode> plan, PvPhysics physics, PlanSummary summary) {
	}

	private PvPlanning() {
	}

	/**
	 * Plans PV over the given slots.
	 *
	 * @param slots         the slots, with their budget and prices
	 * @param physicsConfig the inverter's parameters and the forecast
	 * @param setpointW     the optional external set-point (production
	 *                          negative), or null
	 * @param priorMode     the mode of the previous slot
	 * @return the plan
	 */
	public static Result plan(List<TimeSlot> slots, PvPhysicsConfig physicsConfig, Double setpointW,
			PvMode priorMode) {
		var physics = new PvPhysics(physicsConfig, TimeSlot.durationHours(slots) * 3600);

		// Deviation cost is 0 for PV (producing less than the limit because
		// of clouds isn't a deviation) and there's no deadline: the energy
		// price alone decides whether to curtail.
		var targets = Collections.nCopies(slots.size(), SlotTarget.unconstrained());

		TargetSetpointResolver<PvMode> resolver = (mode, slot) -> resolveTarget(mode, setpointW,
				slots.get(slot).restOfSiteW());
		var model = new PlanableResourceModel<>(MODES_IN_PREFERENCE_ORDER, STATELESS, new PvModeSwitchingMatrix(),
				physics, resolver);

		var table = PlanTableBuilder.build(model, slots, targets);
		// currentState is ignored by the physics (stateless).
		var plan = ExecutionPlanCalculator.walk(table, slots, targets, 0, priorMode, 0);

		var slotHours = TimeSlot.durationHours(slots);
		var slotCount = plan.slots().size();
		var powerPerSlotW = new double[slotCount];
		var costPerSlotEur = new double[slotCount];
		var modePerSlot = new String[slotCount];
		for (var i = 0; i < slotCount; i++) {
			var plannedSlot = plan.slots().get(i);
			powerPerSlotW[i] = plannedSlot.energyUsedWh() / slotHours;
			costPerSlotEur[i] = plannedSlot.costEur();
			modePerSlot[i] = plannedSlot.mode().name();
		}
		return new Result(plan, physics, new PlanSummary(powerPerSlotW, costPerSlotEur, modePerSlot, null));
	}

	/**
	 * The planner's limit to command for a planned slot. Same as the
	 * physics' {@code P_limit}, except that the budget only limits the
	 * command when it is actually binding (below the forecast): a budget that
	 * merely equals the forecast must not curtail real production when the
	 * forecast turns out too low.
	 *
	 * @param physics         the physics the plan was made with
	 * @param physicsConfig   its configuration, including the forecast
	 * @param mode            the planned mode
	 * @param budgetW         the slot's budget (negative)
	 * @param targetSetpointW the planned set-point, or null
	 * @param slot            the slot index
	 * @return the limit to command, in W
	 */
	public static double commandLimitW(PvPhysics physics, PvPhysicsConfig physicsConfig, PvMode mode,
			double budgetW, Double targetSetpointW, int slot) {
		var binding = Math.abs(budgetW) < physicsConfig.availableW(slot) - BUDGET_BINDING_TOLERANCE_W;
		return physics.limitW(mode, binding ? budgetW : Double.MAX_VALUE, targetSetpointW);
	}

	/**
	 * Resolves the set-point a mode's physics uses: nothing in OFF; otherwise
	 * the optional external set-point, honoured in ON/BOOST. FORCED without
	 * one follows the site: produce only what the rest of the site consumes,
	 * so nothing is exported (the physics still keeps at least P_min).
	 *
	 * @param mode        the candidate mode
	 * @param setpointW   the external set-point, or null
	 * @param restOfSiteW the rest of the site's grid power in the slot,
	 *                        import-positive
	 * @return the set-point (production negative), or null
	 */
	static Double resolveTarget(PvMode mode, Double setpointW, double restOfSiteW) {
		if (mode == PvMode.OFF) {
			return null;
		}
		if (mode == PvMode.FORCED && setpointW == null) {
			return -Math.max(0, restOfSiteW);
		}
		return setpointW;
	}
}
