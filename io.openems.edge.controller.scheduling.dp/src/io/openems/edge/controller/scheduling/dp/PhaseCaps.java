package io.openems.edge.controller.scheduling.dp;

import java.util.List;

import io.openems.edge.scheduling.planning.GridRoom;
import io.openems.edge.scheduling.planning.PhaseGuard;

/**
 * The central guard's caps for one cycle (2027-01-01), as the simulator does
 * per quarter: from the grid meter per phase, minus what the capped resources
 * draw now, each resource in turn gets the room left on its phases (the
 * balancing one, the battery, last) and then counts with what it will draw at
 * most. Plain Java, so it is tested without OpenEMS.
 */
final class PhaseCaps {

	/**
	 * One resource that can be capped.
	 *
	 * @param shares    its shares of L1, L2, L3
	 * @param currentW  what it draws now, in W (NaN counts as 0)
	 * @param balancing whether it balances the residual (goes last)
	 */
	record Entry(double[] shares, double currentW, boolean balancing) {
	}

	private PhaseCaps() {
	}

	/**
	 * The caps and, for the balancing resources, what they must deliver for a
	 * phase above its fuse (their peak reserve, 2027-01-01).
	 *
	 * @param caps    per entry its cap in W ({@link Double#MAX_VALUE}: none)
	 * @param demands per entry what it must deliver in W (0: nothing)
	 */
	record Result(double[] caps, double[] demands) {
	}

	/**
	 * The caps and the balancing resources' discharge demand.
	 *
	 * @param room    the connection's room
	 * @param gridW   the grid meter's power per phase, import positive; null
	 *                when not measured per phase
	 * @param entries the resources that can be capped
	 * @return the result, in the entries' order
	 */
	static Result computeAll(GridRoom room, double[] gridW, List<Entry> entries) {
		var demands = new double[entries.size()];
		var caps = compute(room, gridW, entries, demands);
		return new Result(caps, demands);
	}

	/**
	 * The caps.
	 *
	 * @param room    the connection's room
	 * @param gridW   the grid meter's power per phase, import positive; null
	 *                when not measured per phase
	 * @param entries the resources that can be capped
	 * @return per entry its cap in W ({@link Double#MAX_VALUE}: none), in the
	 *         entries' order
	 */
	static double[] compute(GridRoom room, double[] gridW, List<Entry> entries) {
		return compute(room, gridW, entries, new double[entries.size()]);
	}

	private static double[] compute(GridRoom room, double[] gridW, List<Entry> entries, double[] demands) {
		var caps = new double[entries.size()];
		java.util.Arrays.fill(caps, Double.MAX_VALUE);
		if (gridW == null || !room.perPhase()) {
			return caps;
		}
		// What the phases carry without the capped resources.
		var without = gridW.clone();
		for (var e : entries) {
			var now = Double.isNaN(e.currentW()) ? 0 : e.currentW();
			for (var p = 0; p < 3; p++) {
				without[p] -= now * e.shares()[p];
			}
		}
		var guard = new PhaseGuard(room, without);
		for (var pass = 0; pass < 2; pass++) {
			for (var i = 0; i < entries.size(); i++) {
				var e = entries.get(i);
				if (e.balancing() != (pass == 1)) {
					continue;
				}
				caps[i] = guard.maxFor(e.shares());
				if (e.balancing()) {
					demands[i] = guard.excessFor(e.shares());
				}
				var now = Double.isNaN(e.currentW()) ? 0 : Math.max(0, e.currentW());
				guard.add(Math.min(now, caps[i]), e.shares());
			}
		}
		return caps;
	}
}
