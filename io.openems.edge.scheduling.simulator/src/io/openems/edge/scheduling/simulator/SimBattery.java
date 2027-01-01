package io.openems.edge.scheduling.simulator;

import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.StateTransitionResult;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.battery.BatteryMode;
import io.openems.edge.scheduling.planning.battery.BatteryPhysics;
import io.openems.edge.scheduling.planning.battery.BatteryPhysicsConfig;
import io.openems.edge.scheduling.planning.battery.BatteryPlanning;
import io.openems.edge.scheduling.planning.battery.PeakReserve;

/**
 * The simulated battery: plans with {@link BatteryPlanning}, exactly like the
 * Battery Controller, and executes a slot the way the controller does in real
 * time: in its planned mode it picks up the actual residual (surplus or
 * shortfall), within the mode's C-rate and SoC band.
 */
final class SimBattery implements PlanableResource {

	static final String ID = "battery";

	private final BatteryPlanning.Settings settings;
	private final BatteryPhysics physics;
	private double soc;
	private BatteryMode priorMode = BatteryMode.OFF;
	private BatteryPlanning.Result lastPlan;
	private final double slotHours;
	private final PeakReserve reserve;
	private final BatteryPhysicsConfig full;

	SimBattery(Scenario.Battery battery, double slotHours) {
		this.settings = battery.settings();
		this.reserve = battery.reserve();
		this.full = battery.physics();
		this.slotHours = slotHours;
		this.physics = new BatteryPhysics(battery.settings().physics(), slotHours * 3600);
		this.soc = battery.initialSoc();
	}

	@Override
	public String id() {
		return ID;
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) {
		this.lastPlan = BatteryPlanning.plan(slots, this.settings, this.soc, null, this.priorMode, 0);
		return this.lastPlan.summary();
	}

	@Override
	public void executePlan(Instant planStart) {
		// The simulation executes slot 0 itself, see execute().
	}

	@Override
	public OptionalInt slackSlots() {
		return OptionalInt.empty();
	}

	@Override
	public boolean balancesResidual() {
		return true;
	}

	double soc() {
		return this.soc;
	}

	/**
	 * The peak reserve's part of a slot (PeakReserve, the same as the Battery
	 * Controller): with {@code needW} above 0 a phase is above its fuse and the
	 * battery delivers what is missing on top of its own {@code chargeW};
	 * otherwise it refills the reserve within {@code roomW}.
	 *
	 * @param chargeW what the battery does already, charge-positive
	 * @param needW   what it must deliver for the fuse (W, 0: nothing)
	 * @param roomW   the room the guard leaves for charging on top of chargeW
	 * @return the extra power, charge-positive
	 */
	double peakReserve(double chargeW, double needW, double roomW) {
		if (!this.reserve.active()) {
			return 0;
		}
		var extra = 0.0;
		if (needW > 0) {
			var missing = needW - Math.max(0, -chargeW);
			if (missing > 0) {
				extra = -Math.min(missing, this.reserve.maxShaveW(this.full, this.soc, this.slotHours));
				this.shavedKwh += -extra * this.slotHours / 1000;
				if (missing + extra > 1) {
					this.uncoveredSlots++;
				}
			}
		} else if (chargeW >= 0) {
			extra = Math.max(0, Math.min(this.reserve.refillW(this.full, this.soc, this.slotHours), roomW - chargeW));
		}
		if (extra != 0) {
			this.soc = PeakReserve.socAfter(this.full, this.soc, extra, this.slotHours);
		}
		return extra;
	}

	private double shavedKwh;
	private int uncoveredSlots;

	/** The energy the reserve delivered for the fuse over the run, in kWh. */
	double shavedKwh() {
		return this.shavedKwh;
	}

	/** The slots in which a phase stayed above its fuse with the reserve used up. */
	int uncoveredSlots() {
		return this.uncoveredSlots;
	}

	/**
	 * Executes a slot of the last plan: grid trading as planned, otherwise
	 * picking up the actual residual.
	 *
	 * <p>
	 * Charging never takes the site's import above {@code importLimitW} (the
	 * grid connection, as the real EMS must keep to it): the slot's charge
	 * is cut back to the room left. The plan keeps to the limit on the
	 * forecast load; the actual load can be higher.
	 *
	 * @param residualW    the site's grid power without the battery,
	 *                         import-positive
	 * @param slot         the slot's index in the last plan
	 * @param importLimitW the most the site may import, in W
	 * @return what happened
	 */
	Executed execute(double residualW, int slot, double importLimitW) {
		if (this.lastPlan == null) {
			return this.step(BatteryMode.OFF, residualW);
		}
		var planned = this.lastPlan.plan().slots().get(slot);
		var mode = planned.mode();
		if (mode == BatteryMode.GRID_CHARGE || mode == BatteryMode.GRID_DISCHARGE) {
			// Grid trading: the planned move, whatever the actual residual.
			var result = this.physics.apply(this.soc, mode, 0, 0, planned.targetSetpoint());
			return this.take(mode, result, residualW, importLimitW);
		}
		return this.take(mode, this.physics.apply(this.soc, mode, 0, -residualW, null), residualW, importLimitW);
	}

	// Takes a slot's result, its charge cut back to the room under the import
	// limit. The battery moves at one power for part of the slot, so a share
	// of the slot's power is that share of its energy, SoC change and wear.
	private Executed take(BatteryMode mode, StateTransitionResult result, double residualW, double importLimitW) {
		var chargeW = result.energyUsedWh() / this.slotHours;
		var share = 1.0;
		if (chargeW > 0 && residualW + chargeW > importLimitW) {
			share = Math.max(0, importLimitW - residualW) / chargeW;
			this.limitedKwh += chargeW * (1 - share) * this.slotHours / 1000;
		}
		this.soc += (result.nextState() - this.soc) * share;
		this.priorMode = mode;
		return new Executed(mode, chargeW * share, result.deviceCostEur() * share);
	}

	private double limitedKwh;

	/**
	 * The charging cut back by the grid connection over the run.
	 *
	 * @return the energy not charged, in kWh at the grid side
	 */
	double limitedKwh() {
		return this.limitedKwh;
	}

	/**
	 * One slot in the given mode, picking up the residual.
	 *
	 * @param mode      the mode
	 * @param residualW the residual, import-positive
	 * @return what happened
	 */
	Executed step(BatteryMode mode, double residualW) {
		// Charge-positive: a surplus (negative residual) is charged.
		var result = this.physics.apply(this.soc, mode, 0, -residualW, null);
		this.soc = result.nextState();
		this.priorMode = mode;
		return new Executed(mode, result.energyUsedWh() / this.slotHours, result.deviceCostEur());
	}

	/**
	 * One executed slot.
	 *
	 * @param mode             the mode
	 * @param chargeW          the battery's power at the grid side,
	 *                             charge-positive
	 * @param degradationEur   the wear cost
	 */
	record Executed(BatteryMode mode, double chargeW, double degradationEur) {
	}
}
