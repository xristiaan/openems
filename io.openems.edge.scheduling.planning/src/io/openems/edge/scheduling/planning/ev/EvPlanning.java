package io.openems.edge.scheduling.planning.ev;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.ExecutionPlan;
import io.openems.edge.scheduling.algorithm.ExecutionPlanCalculator;
import io.openems.edge.scheduling.algorithm.LeastSlackTimeCalculator;
import io.openems.edge.scheduling.algorithm.PlanTableBuilder;
import io.openems.edge.scheduling.algorithm.PlanableResourceModel;
import io.openems.edge.scheduling.algorithm.SlotTarget;
import io.openems.edge.scheduling.algorithm.StateBuckets;
import io.openems.edge.scheduling.algorithm.TerminalValue;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;

/**
 * The EV's planning, plain Java: while the car is plugged in, the charging
 * mode per slot so it has at least the target SoC at the departure, at the
 * lowest energy cost; beyond the target only where energy is cheap (the
 * extra charge value). The EV-Charging Controller on the Pi and the simulator
 * both call this.
 *
 * <p>
 * The deadline is a target on the departure slot, where the car is gone and
 * its SoC no longer changes: every kWh short costs the Deadline Missed cost.
 * A departure beyond the plan is valued at the plan's end: the energy still
 * needed will be bought later at the average buy price, and what can't be
 * charged in the time left at the maximum power costs the Deadline Missed
 * cost.
 */
public final class EvPlanning {

	private static final StateBuckets SOC_BUCKETS = new StateBuckets(0.0, 1.0, 0.01);
	// FORCED is a user override, never planned. The DP indexes modes by
	// ordinal, so the planned ones must be the enum's first three.
	private static final EvMode[] PLANNED_MODES = { EvMode.OFF, EvMode.ON, EvMode.BOOST };

	/**
	 * The EV's planning parameters (everything but its current state).
	 *
	 * @param physics                     the physical parameters
	 * @param deadlineMissedCostEurPerKwh the cost per kWh short at the
	 *                                        departure
	 * @param extraChargeValueFactor      what a kWh beyond the target is
	 *                                        worth, as a fraction of the
	 *                                        plan's average buy price
	 * @param minSlotsInMode              the minimum on / off time
	 * @param startCostEur                the cost of starting to charge
	 */
	public record Settings(EvPhysicsConfig physics, double deadlineMissedCostEurPerKwh,
			double extraChargeValueFactor, int minSlotsInMode, double startCostEur) {
	}

	/**
	 * The current charging session.
	 *
	 * @param departureSlot the first slot the car is gone (may lie beyond
	 *                          the plan)
	 * @param targetSoc     the SoC wanted at the departure
	 */
	public record Session(int departureSlot, double targetSoc) {
	}

	/**
	 * A plan.
	 *
	 * @param plan    the execution plan, one planned slot per time slot
	 * @param summary the summary for the DP arbitration
	 * @param slack   the slots left before charging must start at full
	 *                    power to reach the target, or empty if reached
	 */
	public record Result(ExecutionPlan<EvMode> plan, PlanSummary summary, OptionalInt slack) {
	}

	private EvPlanning() {
	}

	/**
	 * Plans the charging of a plugged-in car.
	 *
	 * @param slots         the slots, with their budget and prices
	 * @param settings      the parameters
	 * @param currentSoc    the car's SoC now
	 * @param session       the departure and target
	 * @param priorMode     the mode of the previous slot
	 * @param lockRemaining the slots the prior mode is still locked for
	 * @return the plan
	 */
	public static Result plan(List<TimeSlot> slots, Settings settings, double currentSoc, Session session,
			EvMode priorMode, int lockRemaining) {
		var physics = new EvPhysics(settings.physics(), session.departureSlot());
		var capacityKwh = settings.physics().capacityWh() / 1000.0;
		var target = Math.min(session.targetSoc(), settings.physics().chargeLimitSoc());

		var targets = new ArrayList<SlotTarget>(slots.size());
		for (var i = 0; i < slots.size(); i++) {
			targets.add(i == session.departureSlot()
					? new SlotTarget(target, Double.POSITIVE_INFINITY,
							settings.deadlineMissedCostEurPerKwh() * capacityKwh, 0, 0, 0)
					: SlotTarget.unconstrained());
		}
		var model = new PlanableResourceModel<>(PLANNED_MODES, SOC_BUCKETS,
				new EvModeSwitchingMatrix(settings.minSlotsInMode(), settings.startCostEur()), physics,
				(mode, slot) -> target, terminalValue(slots, settings, session, target));
		var table = PlanTableBuilder.build(model, slots, targets);
		var plan = ExecutionPlanCalculator.walk(table, slots, targets, currentSoc,
				priorMode == EvMode.FORCED ? EvMode.BOOST : priorMode, lockRemaining);

		var slotHours = EvPhysics.SLOT_DURATION_SECONDS / 3600.0;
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
		return new Result(plan, new PlanSummary(powerPerSlotW, costPerSlotEur, modePerSlot, socPerSlot),
				slack(physics, currentSoc, session, target));
	}

	/**
	 * Least Slack Time: the slots left before the car must charge at full
	 * power to still reach the target at the departure.
	 *
	 * @param physics    the physics of this session
	 * @param currentSoc the SoC now
	 * @param session    the session
	 * @param target     the target SoC (capped at the charge limit)
	 * @return the slack, or empty if the target is reached already
	 */
	static OptionalInt slack(EvPhysics physics, double currentSoc, Session session, double target) {
		if (currentSoc >= target - 1e-6 || session.departureSlot() <= 0) {
			return OptionalInt.empty();
		}
		return OptionalInt.of(LeastSlackTimeCalculator.slack(physics, EvMode.BOOST, currentSoc, 0,
				session.departureSlot() - 1, target, soc -> soc >= target - 1e-6));
	}

	private static TerminalValue terminalValue(List<TimeSlot> slots, Settings settings, Session session,
			double target) {
		if (slots.isEmpty()) {
			return TerminalValue.NONE;
		}
		var c = settings.physics();
		var capacityKwh = c.capacityWh() / 1000.0;
		var averageBuy = slots.stream().mapToDouble(TimeSlot::buyPriceEurPerKwh).average().getAsDouble();
		var extraEurPerKwh = settings.extraChargeValueFactor() * averageBuy;
		if (session.departureSlot() < slots.size()) {
			// Departure within the plan: its target slot already costs a
			// shortfall; the end only values charge beyond the target.
			return soc -> Math.max(0, soc - target) * capacityKwh * extraEurPerKwh;
		}
		var slotsLeft = session.departureSlot() - slots.size();
		var chargeableKwh = slotsLeft * c.maxPowerW() / 1000.0 * EvPhysics.SLOT_DURATION_SECONDS / 3600.0
				* c.chargeEfficiency();
		return soc -> {
			var neededKwh = Math.max(0, target - soc) * capacityKwh;
			var shortKwh = Math.max(0, neededKwh - chargeableKwh);
			return -(neededKwh - shortKwh) * averageBuy / c.chargeEfficiency()
					- shortKwh * settings.deadlineMissedCostEurPerKwh()
					+ Math.max(0, soc - target) * capacityKwh * extraEurPerKwh;
		};
	}
}
