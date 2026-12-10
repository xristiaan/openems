package io.openems.edge.scheduling.algorithm;

import java.util.ArrayList;
import java.util.List;

/**
 * Calculate Execution Plan: the forward walk. Starts from the real measured
 * current state and, at each step, picks the mode with the lowest slot cost
 * plus cost-to-go evaluated at the <em>true continuous</em> state
 * (interpolated between the table's buckets), then advances that true state
 * through the State-Transition Function — never a rounded bucket — so
 * rounding error never compounds across slots.
 */
public final class ExecutionPlanCalculator {

	private ExecutionPlanCalculator() {
	}

	/**
	 * Walks the table forward from the current real state to produce an
	 * execution plan.
	 *
	 * @param <M>            the controller's own mode type
	 * @param table          the planning table from {@link PlanTableBuilder}
	 * @param slots          the same per-slot energy price/power budget used
	 *                           to build {@code table}
	 * @param targets        the same per-slot deviation-cost targets used to
	 *                           build {@code table}
	 * @param currentState   the real, measured current state (not a bucket
	 *                           value)
	 * @param currentMode    the mode the device is actually in right now
	 * @param lockRemaining  the device's actual remaining forced-dwell count
	 *                           right now (0 if free to switch)
	 * @return the execution plan
	 */
	public static <M extends Enum<M>> ExecutionPlan<M> walk(PlanTable<M> table, List<TimeSlot> slots,
			List<SlotTarget> targets, double currentState, M currentMode, int lockRemaining) {
		var model = table.model();
		var plannedSlots = new ArrayList<PlannedSlot<M>>(table.slotCount());

		var state = currentState;
		var priorMode = currentMode;
		var lock = lockRemaining;

		for (var slot = 0; slot < table.slotCount(); slot++) {
			// Choose at the true state, not the nearest bucket's choice: the
			// slot's own cost plus the interpolated cost-to-go, with the same
			// candidates and tie order as the backward pass.
			M mode = null;
			var best = Double.POSITIVE_INFINITY;
			for (var candidate : PlanTableBuilder.candidatesFor(model.modes(), model.switchingMatrix(), priorMode,
					lock)) {
				var total = PlanTableBuilder.costOf(model, slots.get(slot), targets.get(slot), table, slot,
						table.slotCount(), state, priorMode, lock, candidate);
				if (total < best) {
					best = total;
					mode = candidate;
				}
			}
			if (mode == null) {
				mode = table.get(slot, model.buckets().indexOf(state), priorMode, lock).bestMode();
			}

			var targetSetpoint = model.targetSetpointResolver().resolve(mode, slot);
			var timeSlot = slots.get(slot);
			var result = model.stateTransitionFunction().apply(state, mode, slot, timeSlot.availablePowerW(),
					targetSetpoint);
			var costEur = SlotCost.of(timeSlot, targets.get(slot), model.switchingMatrix(), priorMode, mode, state,
					result);

			plannedSlots.add(new PlannedSlot<>(mode, targetSetpoint, result.energyUsedWh(), costEur,
					result.nextState()));

			lock = ModeLock.next(model.switchingMatrix(), priorMode, lock, mode);
			priorMode = mode;
			state = result.nextState();
		}

		return new ExecutionPlan<>(plannedSlots);
	}
}
