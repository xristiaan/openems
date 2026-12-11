package io.openems.edge.scheduling.simulator;

import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.battery.BatteryMode;
import io.openems.edge.scheduling.planning.battery.BatteryPhysics;
import io.openems.edge.scheduling.planning.battery.BatteryPlanning;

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

	SimBattery(Scenario.Battery battery, double slotHours) {
		this.settings = battery.settings();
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
	 * Executes a slot of the last plan: grid trading as planned, otherwise
	 * picking up the actual residual.
	 *
	 * @param residualW the site's grid power without the battery,
	 *                      import-positive
	 * @param slot      the slot's index in the last plan
	 * @return what happened
	 */
	Executed execute(double residualW, int slot) {
		if (this.lastPlan == null) {
			return this.step(BatteryMode.OFF, residualW);
		}
		var planned = this.lastPlan.plan().slots().get(slot);
		var mode = planned.mode();
		if (mode == BatteryMode.GRID_CHARGE || mode == BatteryMode.GRID_DISCHARGE) {
			// Grid trading: the planned move, whatever the actual residual.
			var result = this.physics.apply(this.soc, mode, 0, 0, planned.targetSetpoint());
			this.soc = result.nextState();
			this.priorMode = mode;
			return new Executed(mode, result.energyUsedWh() / this.slotHours, result.deviceCostEur());
		}
		return this.step(mode, residualW);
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
