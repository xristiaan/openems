package io.openems.edge.scheduling.api;

import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.scheduling.planning.PlanableResource;

/**
 * A Plan-able resource that runs as an OpenEMS Controller on the Pi. The
 * contract itself ({@link PlanableResource}) is plain Java, so the same
 * planning runs in the command-line simulator.
 *
 * <p>
 * The central guard (2027-01-01, the Scheduling DP Controller with a
 * {@link io.openems.edge.scheduling.planning.PhaseGuard}) keeps every phase of
 * the grid connection below its fuse while a slot runs. A resource that can
 * be capped tells its phases and what it draws now, and respects the cap it
 * gets each cycle; one that cannot (a comfort zone steers a set-point, not a
 * power) keeps the defaults and is left alone.
 */
public interface PlanableController extends PlanableResource, OpenemsComponent {

	/**
	 * This resource's shares of L1, L2, L3 (adding up to 1).
	 *
	 * @return the shares, or null when it cannot be capped
	 */
	default double[] phaseShares() {
		return null;
	}

	/**
	 * What this resource draws from the grid side now, in W (consumption and
	 * charging positive).
	 *
	 * @return the power, or NaN when unknown
	 */
	default double currentPowerW() {
		return Double.NaN;
	}

	/**
	 * The most this resource may draw from now on, until the next cap; set by
	 * the central guard every cycle before the resources run.
	 *
	 * @param maxW the cap in W; {@link Double#MAX_VALUE} for none
	 */
	default void setPowerCapW(double maxW) {
	}

	/**
	 * What this resource must deliver (discharge) now because a phase is above
	 * its fuse (peak shaving, 2027-01-01); set by the central guard every cycle
	 * for a resource that balances the residual (the battery, with its peak
	 * reserve).
	 *
	 * @param demandW the power in W, 0 for nothing
	 */
	default void setPeakDemandW(double demandW) {
	}

	/**
	 * What this resource can deliver for a peak now, in W: the battery's
	 * discharge from its peak reserve (Switch-on Advice: "orange"). 0 for
	 * the rest.
	 *
	 * @return the power
	 */
	default double peakSupportW() {
		return 0;
	}
}
