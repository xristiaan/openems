package io.openems.edge.scheduling.planning;

/**
 * Keeps every phase below the main fuse while a slot runs, as a load manager
 * does: starting from what the phases carry without the steered resources,
 * each steered resource in turn gets at most the room left on its phases and
 * then adds what it draws. Shared by the controller and the simulator
 * (2027-01-01). Without per-phase room ({@link GridRoom#perPhase()} false) it
 * caps nothing.
 */
public final class PhaseGuard {

	private final GridRoom room;
	private final double[] phaseW;

	/**
	 * Starts a slot.
	 *
	 * @param room   the connection's room
	 * @param phaseW what L1, L2, L3 carry without the steered resources, in W
	 *               (copied); null when the phases are unknown
	 */
	public PhaseGuard(GridRoom room, double[] phaseW) {
		this.room = room;
		this.phaseW = phaseW == null || !room.perPhase() ? null : phaseW.clone();
	}

	/**
	 * Whether this guard caps anything.
	 *
	 * @return true with per-phase room and known phases
	 */
	public boolean active() {
		return this.phaseW != null;
	}

	/**
	 * Adds a power on its phases (production negative).
	 *
	 * @param powerW the power, in W
	 * @param shares its shares of L1, L2, L3
	 */
	public void add(double powerW, double[] shares) {
		if (this.phaseW == null) {
			return;
		}
		for (var p = 0; p < 3; p++) {
			this.phaseW[p] += powerW * shares[p];
		}
	}

	/**
	 * The most a resource with these shares may draw now.
	 *
	 * @param shares its shares of L1, L2, L3
	 * @return the power in W; {@link Double#MAX_VALUE} when the guard is not
	 *         active
	 */
	public double maxFor(double[] shares) {
		return this.phaseW == null ? Double.MAX_VALUE : this.room.roomFor(this.phaseW, shares);
	}

	/**
	 * What a resource with these shares must deliver (discharge) so that no
	 * phase it is on stays above its fuse (peak shaving, 2027-01-01): a
	 * three-phase battery delivers a third on each phase, so 1 kW too much on
	 * L1 takes 3 kW.
	 *
	 * @param shares its shares of L1, L2, L3
	 * @return the power in W, 0 when every phase is within its fuse or the
	 *         guard is not active
	 */
	public double excessFor(double[] shares) {
		return this.phaseW == null ? 0 : Math.max(0, -this.room.signedRoomFor(this.phaseW, shares));
	}
}
