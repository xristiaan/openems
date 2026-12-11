package io.openems.edge.scheduling.simulator;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.pv.PvMode;
import io.openems.edge.scheduling.planning.pv.PvPhysicsConfig;
import io.openems.edge.scheduling.planning.pv.PvPlanning;

/**
 * The simulated PV system: plans with {@link PvPlanning}, exactly like the PV
 * Controller, and executes a slot with the same command limit (the budget
 * only limits when it is binding).
 */
final class SimPv implements PlanableResource {

	static final String ID = "pv";

	private final Scenario.Pv pv;
	private double[] forecastW = new double[0];
	private PvMode priorMode = PvMode.ON;
	private PvPlanning.Result lastPlan;
	private PvPhysicsConfig lastConfig;

	SimPv(Scenario.Pv pv) {
		this.pv = pv;
	}

	/**
	 * Sets this planning cycle's forecast, as the PV Controller reads it from
	 * its predictor.
	 *
	 * @param forecastW one value per slot of the horizon, in W
	 */
	void setForecast(double[] forecastW) {
		this.forecastW = forecastW.clone();
	}

	private PvPhysicsConfig config(int slotCount) {
		var forecast = new double[slotCount];
		System.arraycopy(this.forecastW, 0, forecast, 0, Math.min(slotCount, this.forecastW.length));
		return new PvPhysicsConfig(this.pv.inverterRatedW(), this.pv.pFracMin(), this.pv.pFracMax(),
				this.pv.curtailmentSupported(), forecast);
	}

	@Override
	public String id() {
		return ID;
	}

	@Override
	public Optional<double[]> productionForecastW(int slotCount) {
		var config = this.config(slotCount);
		var out = new double[slotCount];
		for (var i = 0; i < slotCount; i++) {
			out[i] = config.availableW(i);
		}
		return Optional.of(out);
	}

	@Override
	public double[] curtailableProductionW(int slotCount) {
		var config = this.config(slotCount);
		var out = new double[slotCount];
		for (var i = 0; i < slotCount; i++) {
			out[i] = config.curtailableW(i);
		}
		return out;
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) {
		this.lastConfig = this.config(slots.size());
		this.lastPlan = PvPlanning.plan(slots, this.lastConfig, null, this.priorMode);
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

	/**
	 * Executes the first slot of the last plan: the production is what the
	 * sun actually allows, under the commanded limit.
	 *
	 * @param budgetW the slot's budget from the arbitration (negative)
	 * @param actualW what the sun actually allows, in W
	 * @param slot    the slot's index in the last plan
	 * @return what happened
	 */
	Executed execute(double budgetW, double actualW, int slot) {
		var available = Math.max(0, Math.min(actualW, this.pv.inverterRatedW()));
		if (this.lastPlan == null) {
			return new Executed(PvMode.ON, available, available);
		}
		var planned = this.lastPlan.plan().slots().get(slot);
		this.priorMode = planned.mode();
		var limitW = PvPlanning.commandLimitW(this.lastPlan.physics(), this.lastConfig, planned.mode(), budgetW,
				planned.targetSetpoint(), slot);
		return new Executed(planned.mode(), Math.min(available, limitW), available);
	}

	/**
	 * One executed slot.
	 *
	 * @param mode       the mode
	 * @param producedW  the production, in W (positive)
	 * @param availableW what it could have produced uncurtailed, in W
	 */
	record Executed(PvMode mode, double producedW, double availableW) {
	}
}
