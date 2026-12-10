package io.openems.edge.scheduling.planning.ev;

import io.openems.edge.scheduling.algorithm.ModeSwitchingMatrix;
import io.openems.edge.scheduling.algorithm.ModeTransition;

/**
 * Every transition allowed, at a start cost when charging starts; OFF, ON
 * and BOOST stay at least the minimum on/off time (cars and chargers don't
 * like frequent starts and stops), FORCED one slot.
 */
public final class EvModeSwitchingMatrix implements ModeSwitchingMatrix<EvMode> {

	private final int minSlotsInMode;
	private final double startCostEur;

	/**
	 * Creates the matrix.
	 *
	 * @param minSlotsInMode the minimum on / off time, in slots
	 * @param startCostEur   the cost of starting to charge
	 */
	public EvModeSwitchingMatrix(int minSlotsInMode, double startCostEur) {
		this.minSlotsInMode = Math.max(1, minSlotsInMode);
		this.startCostEur = startCostEur;
	}

	@Override
	public ModeTransition transition(EvMode priorMode, EvMode currentMode) {
		var starts = priorMode == EvMode.OFF && currentMode != EvMode.OFF;
		return starts && this.startCostEur > 0 ? new ModeTransition(true, this.startCostEur) : ModeTransition.FREE;
	}

	@Override
	public int minSlotsInMode(EvMode mode) {
		return mode == EvMode.FORCED ? 1 : this.minSlotsInMode;
	}
}
