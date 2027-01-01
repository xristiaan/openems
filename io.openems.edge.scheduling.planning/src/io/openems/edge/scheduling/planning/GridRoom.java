package io.openems.edge.scheduling.planning;

/**
 * The room the grid connection leaves the steered resources, shared by the
 * controller and the simulator so that both plan the same way (2027-01-01).
 *
 * <p>
 * Per slot the import room is the connection minus the load not planned by
 * the arbitration (its base load) and a known peak within the slot (a sauna
 * heating up). On a three-phase connection whose steered resources' phase
 * shares are known, it is also limited per phase: the fuse of each phase
 * (the capacity divided by three) minus what that phase carries, divided by
 * the largest share a steered resource has on that phase, so that a plan
 * fits every phase. Production is not counted on: it may not come.
 *
 * <p>
 * While a slot runs, {@link PhaseGuard} keeps the phases below the fuse with
 * the actual values.
 */
public final class GridRoom {

	private final double importCapacityW;
	private final double exportCapacityW;
	private final double[] steeredShares;

	/**
	 * Creates the room of a connection.
	 *
	 * @param importCapacityW the connection's import capacity, all phases
	 *                        together, in W
	 * @param exportCapacityW the export capacity as a positive magnitude, in W
	 * @param steeredShares   per steered resource its shares of L1, L2, L3
	 *                        (each adding up to 1); null or empty on a
	 *                        single-phase connection or when the phases are
	 *                        unknown (then only the total counts)
	 */
	public GridRoom(double importCapacityW, double exportCapacityW, double[][] steeredShares) {
		this.importCapacityW = importCapacityW;
		this.exportCapacityW = exportCapacityW;
		double[] max = null;
		if (steeredShares != null && steeredShares.length > 0) {
			max = new double[3];
			for (var s : steeredShares) {
				for (var p = 0; p < 3; p++) {
					max[p] = Math.max(max[p], s[p]);
				}
			}
		}
		this.steeredShares = max;
	}

	/**
	 * Whether the room is limited per phase.
	 *
	 * @return true on a three-phase connection with known shares
	 */
	public boolean perPhase() {
		return this.steeredShares != null;
	}

	/**
	 * The fuse of one phase.
	 *
	 * @return the import capacity divided by three, in W
	 */
	public double phaseCapacityW() {
		return this.importCapacityW / 3;
	}

	/**
	 * The import capacity of the whole connection.
	 *
	 * @return the capacity in W
	 */
	public double importCapacityW() {
		return this.importCapacityW;
	}

	/**
	 * The import room of one slot for the steered resources.
	 *
	 * @param loadW      the load the arbitration does not plan, in W
	 * @param peakExtraW a known peak within the slot above its average, in W
	 * @param loadPhaseW the load's spread over L1, L2, L3 (any scale), or null
	 *                   for evenly
	 * @param peakPhaseW the peak's spread, or null for the load's
	 * @return the room in W, at least 0
	 */
	public double importRoomW(double loadW, double peakExtraW, double[] loadPhaseW, double[] peakPhaseW) {
		var room = Math.max(0, this.importCapacityW - loadW - peakExtraW);
		if (this.steeredShares == null) {
			return room;
		}
		var load = phaseLoad(loadW, loadPhaseW, peakExtraW, peakPhaseW);
		for (var p = 0; p < 3; p++) {
			if (this.steeredShares[p] > 0) {
				room = Math.min(room, Math.max(0, this.phaseCapacityW() - load[p]) / this.steeredShares[p]);
			}
		}
		return room;
	}

	/**
	 * The export room of one slot: the base load absorbs production too.
	 *
	 * @param loadW the load the arbitration does not plan, in W
	 * @return the room in W, at least 0
	 */
	public double exportRoomW(double loadW) {
		return Math.max(0, this.exportCapacityW + loadW);
	}

	/**
	 * The most a resource with these shares may draw without a phase going
	 * above its fuse.
	 *
	 * @param phaseW what each phase carries without it, in W
	 * @param shares its shares of L1, L2, L3
	 * @return the power in W, at least 0
	 */
	public double roomFor(double[] phaseW, double[] shares) {
		return Math.max(0, this.signedRoomFor(phaseW, shares));
	}

	/**
	 * As {@link #roomFor}, but negative when a phase is already above its fuse:
	 * then minus the power a resource with these shares must deliver (discharge)
	 * to bring every phase back.
	 *
	 * @param phaseW what each phase carries without it, in W
	 * @param shares its shares of L1, L2, L3
	 * @return the power in W
	 */
	public double signedRoomFor(double[] phaseW, double[] shares) {
		var room = Double.MAX_VALUE;
		for (var p = 0; p < 3; p++) {
			if (shares[p] > 0) {
				room = Math.min(room, (this.phaseCapacityW() - phaseW[p]) / shares[p]);
			}
		}
		return room;
	}

	/**
	 * A load per phase: its spread (else evenly) scaled to its total, with the
	 * peak within the slot on the peak's spread (else the load's).
	 *
	 * @param loadW      the load, in W
	 * @param loadPhaseW its spread over L1, L2, L3 (any scale), or null
	 * @param peakExtraW the peak above the average, in W
	 * @param peakPhaseW the peak's spread, or null
	 * @return the load per phase, in W
	 */
	public static double[] phaseLoad(double loadW, double[] loadPhaseW, double peakExtraW, double[] peakPhaseW) {
		var lsum = loadPhaseW == null ? 0 : loadPhaseW[0] + loadPhaseW[1] + loadPhaseW[2];
		var psum = peakPhaseW == null ? 0 : peakPhaseW[0] + peakPhaseW[1] + peakPhaseW[2];
		var out = new double[3];
		for (var p = 0; p < 3; p++) {
			var share = lsum > 0 ? loadPhaseW[p] / lsum : 1.0 / 3;
			out[p] = loadW * share + peakExtraW * (psum > 0 ? peakPhaseW[p] / psum : share);
		}
		return out;
	}
}
