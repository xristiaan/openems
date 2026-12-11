package io.openems.edge.scheduling.simulator;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.heatpump.Circuit;
import io.openems.edge.scheduling.planning.heatpump.HeatConsumer;
import io.openems.edge.scheduling.planning.heatpump.HeatPumpMode;
import io.openems.edge.scheduling.planning.heatpump.HeatPumpPlanning;
import io.openems.edge.scheduling.planning.zone.ComfortZoneMode;
import io.openems.edge.scheduling.planning.zone.DeviceType;
import io.openems.edge.scheduling.planning.zone.Efficiency;
import io.openems.edge.scheduling.planning.zone.ZoneHeatConsumer;
import io.openems.edge.scheduling.planning.zone.ZoneModeSwitchingMatrix;
import io.openems.edge.scheduling.planning.zone.ZonePhysics;
import io.openems.edge.scheduling.planning.zone.ZonePhysicsConfig;
import io.openems.edge.scheduling.planning.zone.ZonePlanning;

/**
 * The simulated heat pump and the zones it heats: plans with
 * {@link HeatPumpPlanning} like the Heat-Pump Controller, and executes a slot
 * with the actual outdoor temperature: each zone heats in its planned mode
 * towards its set point, the heat pump delivers that heat (the boiler what it
 * can't, for a hybrid). A dumb instance is a plain thermostat: every zone
 * follows its schedule (the reference).
 */
final class SimHeatPump implements PlanableResource {

	static final String ID = "heatPump";

	private final Scenario.HeatPump heatPump;
	private final ZoneId zoneId;
	private final double slotHours;
	private final boolean dumb;
	private final double[] roomC;
	private final ComfortZoneMode[] priorMode;
	private HeatPumpMode priorHeatPumpMode = HeatPumpMode.NORMAL;
	private double[] outdoorForecastC = { 10 };
	private List<Instant> starts = List.of();
	private ZonePlanning[] planning;
	private ZonePlanning.Result[][] lastZonePlans;
	private double comfortKh;

	SimHeatPump(Scenario.HeatPump heatPump, ZoneId zoneId, double slotHours, boolean dumb) {
		this.heatPump = heatPump;
		this.zoneId = zoneId;
		this.slotHours = slotHours;
		this.dumb = dumb;
		var n = heatPump.zones().size();
		this.roomC = new double[n];
		this.priorMode = new ComfortZoneMode[n];
		for (var i = 0; i < n; i++) {
			this.roomC[i] = heatPump.zones().get(i).initialC();
			this.priorMode[i] = ComfortZoneMode.ON;
		}
	}

	@Override
	public String id() {
		return ID;
	}

	/**
	 * Sets what the next plan knows: the outdoor temperature forecast and the
	 * slots' start times (for the schedules).
	 *
	 * @param outdoorC the forecast, one per slot
	 * @param starts   the slots' starts
	 */
	void setForecast(double[] outdoorC, List<Instant> starts) {
		this.outdoorForecastC = outdoorC.clone();
		this.starts = List.copyOf(starts);
	}

	private ZonePhysicsConfig physics(Scenario.HeatZone zone, double[] outdoorC) {
		return new ZonePhysicsConfig(true, zone.capacityKwhPerK(), zone.heatLossWPerK(), zone.emitterW(),
				zone.emitterW(), zone.minC(), zone.maxC(), Efficiency.parse("", ""), outdoorC, zone.gainsW(), 1,
				this.slotHours);
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) {
		var zones = this.heatPump.zones();
		var children = new ArrayList<HeatConsumer>();
		this.planning = new ZonePlanning[zones.size()];
		this.lastZonePlans = new ZonePlanning.Result[zones.size()][1];
		var boost = HeatPumpPlanning.boostCopFactor(this.heatPump.config(), this.outdoorForecastC,
				Circuit.SPACE_HEATING);
		for (var z = 0; z < zones.size(); z++) {
			var zone = zones.get(z);
			var schedule = new double[slots.size()];
			for (var i = 0; i < schedule.length; i++) {
				schedule[i] = zone.schedule().targetC(this.starts.get(Math.min(i, this.starts.size() - 1)),
						this.zoneId);
			}
			var physics = this.physics(zone, this.outdoorForecastC);
			var template = new ZonePlanning(physics, new ZoneModeSwitchingMatrix(DeviceType.MODULATING, 0, 1, 1),
					zone.boostOffsetK(), zone.cost(), zone.endOfHorizonFactor(), null, schedule);
			var child = new ZoneHeatConsumer(zone.id(), physics, template, this.roomC[z], this.priorMode[z],
					this.lastZonePlans[z]);
			this.planning[z] = child.planning(this.slotHours, boost);
			children.add(child);
		}
		var result = HeatPumpPlanning.plan(slots, this.heatPump.config(), this.outdoorForecastC, children,
				this.priorHeatPumpMode);
		return result.summary();
	}

	@Override
	public void executePlan(Instant planStart) {
		// The simulation executes the slots itself, see execute().
	}

	@Override
	public OptionalInt slackSlots() {
		return OptionalInt.empty();
	}

	/**
	 * Executes a slot of the last plan (a dumb instance: the schedule).
	 *
	 * @param slot     the slot's index in the last plan
	 * @param start    the slot's start
	 * @param outdoorC the actual outdoor temperature, in °C
	 * @param buyEurPerKwh the actual electricity price
	 * @return what happened
	 */
	Executed execute(int slot, Instant start, double outdoorC, double buyEurPerKwh) {
		var config = this.heatPump.config();
		var hybrid = config.hybrid();
		var copNormal = config.cop(Circuit.SPACE_HEATING, outdoorC, false);
		var gasOnly = config.gasOnly(outdoorC, buyEurPerKwh, copNormal);
		var heatPumpLeftW = gasOnly ? 0 : config.maxHeatW(outdoorC);
		var heatLeftW = heatPumpLeftW + (hybrid != null ? hybrid.boilerHeatW() : 0);
		var normalW = 0.0;
		var boostW = 0.0;
		var zones = this.heatPump.zones();
		String mode = null;
		for (var z = 0; z < zones.size(); z++) {
			var zone = zones.get(z);
			var target = zone.schedule().targetC(start, this.zoneId);
			ComfortZoneMode zoneMode;
			Double setpoint;
			if (this.dumb || this.lastZonePlans == null) {
				zoneMode = ComfortZoneMode.ON;
				setpoint = target;
			} else {
				zoneMode = this.lastZonePlans[z][0].plan().slots().get(slot).mode();
				setpoint = this.planning[z].setpointFor(zoneMode, slot);
			}
			var physics = new ZonePhysics(this.physics(zone, new double[] { outdoorC }));
			// A hybrid pre-heats (BOOST) with the heat pump only.
			var result = physics.apply(this.roomC[z], zoneMode, 0, zoneMode.isBoost() ? heatPumpLeftW : heatLeftW,
					setpoint);
			var heatW = result.energyUsedWh() / this.slotHours;
			heatLeftW = Math.max(0, heatLeftW - heatW);
			heatPumpLeftW = Math.max(0, heatPumpLeftW - heatW);
			if (zoneMode.isBoost()) {
				boostW += heatW;
			} else {
				normalW += heatW;
			}
			this.roomC[z] = result.nextState();
			this.priorMode[z] = zoneMode;
			this.comfortKh += Math.max(0, target - this.roomC[z]) * this.slotHours;
			if (z == 0) {
				mode = zoneMode.name();
			}
		}
		var heatW = normalW + boostW;
		double electricW;
		double gasHeatW;
		if (gasOnly) {
			electricW = 0;
			gasHeatW = heatW;
		} else {
			var fromHeatPumpW = Math.min(heatW, config.maxHeatW(outdoorC));
			var share = heatW > 0 ? fromHeatPumpW / heatW : 0;
			electricW = share * (normalW / copNormal + boostW / config.cop(Circuit.SPACE_HEATING, outdoorC, true));
			gasHeatW = heatW - fromHeatPumpW;
		}
		this.priorHeatPumpMode = electricW <= 0 ? HeatPumpMode.BLOCKED
				: boostW > 0 ? HeatPumpMode.BOOST : HeatPumpMode.NORMAL;
		var gasKwh = hybrid == null ? 0 : gasHeatW * this.slotHours / 1000 / hybrid.boilerEfficiency();
		var gasEur = hybrid == null ? 0 : gasKwh * hybrid.gasEurPerKwh();
		return new Executed(electricW, heatW, gasKwh, gasEur, this.roomC[0], mode);
	}

	/**
	 * The degree hours below the targets so far (summed over the zones).
	 *
	 * @return K·h
	 */
	double comfortKh() {
		return this.comfortKh;
	}

	/**
	 * One executed slot.
	 *
	 * @param electricW the heat pump's power, in W
	 * @param heatW     the heat delivered, in W
	 * @param gasKwh    the boiler's gas, in kWh
	 * @param gasEur    its cost
	 * @param roomC     the first zone's temperature at the end, in °C
	 * @param zoneMode  the first zone's mode
	 */
	record Executed(double electricW, double heatW, double gasKwh, double gasEur, double roomC, String zoneMode) {
	}
}
