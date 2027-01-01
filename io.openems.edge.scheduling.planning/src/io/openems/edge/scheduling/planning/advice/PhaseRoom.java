package io.openems.edge.scheduling.planning.advice;

import java.util.List;

/**
 * The room on the connection per phase (Switch-on Advice spec, 2027-01-02),
 * in A: now (main fuse minus the measured current), after steering (plus what
 * the EMS can free: the steered resources' consumption on that phase) and of
 * which the battery's peak reserve (its discharge at full power, spread over
 * its phases). Shared by the Pi's central guard and the simulator.
 *
 * @param nowA      the room now per phase (negative: above the fuse)
 * @param steeredA  the room once the EMS has turned down what it steers
 * @param batteryA  what the battery's peak reserve adds on top
 */
public record PhaseRoom(double[] nowA, double[] steeredA, double[] batteryA) {

	/** The phase voltage. */
	public static final double VOLTAGE = 230;

	/**
	 * A steered resource now.
	 *
	 * @param shares   its share per phase
	 * @param currentW its consumption now, W (charging a battery counts
	 *                 positive; feeding in or unknown counts nothing)
	 * @param supportW what it can deliver for a peak, W (the battery's peak
	 *                 reserve; 0 for the rest)
	 */
	public record Resource(double[] shares, double currentW, double supportW) {
	}

	/**
	 * Computes the room.
	 *
	 * @param phaseCapacityW the main fuse per phase, in W
	 * @param gridPhaseW     the grid meter per phase, import positive, W
	 * @param resources      the steered resources
	 * @return the room, or null when the grid is not measured per phase
	 */
	public static PhaseRoom of(double phaseCapacityW, double[] gridPhaseW, List<Resource> resources) {
		if (gridPhaseW == null || gridPhaseW.length != 3 || !Double.isFinite(phaseCapacityW)) {
			return null;
		}
		var now = new double[3];
		var steered = new double[3];
		var battery = new double[3];
		for (var p = 0; p < 3; p++) {
			now[p] = (phaseCapacityW - gridPhaseW[p]) / VOLTAGE;
			steered[p] = now[p];
		}
		for (var r : resources) {
			if (r.shares() == null) {
				continue;
			}
			for (var p = 0; p < 3; p++) {
				if (Double.isFinite(r.currentW()) && r.currentW() > 0) {
					steered[p] += r.currentW() * r.shares()[p] / VOLTAGE;
				}
				if (r.supportW() > 0) {
					battery[p] += r.supportW() * r.shares()[p] / VOLTAGE;
				}
			}
		}
		return new PhaseRoom(now, steered, battery);
	}
}
