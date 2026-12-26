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
	private double[] ghiForecast = { Double.NaN };
	private double[][] zoneHeatForecastW = null;
	private List<Instant> starts = List.of();
	private ZonePlanning[] planning;
	private ZonePlanning.Result[][] lastZonePlans;
	private double comfortKh;
	private double backupKwh;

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
	 * @param ghiWm2   the global irradiance, one per slot (NaN for none)
	 * @param zoneHeatW the free heat per zone and slot (W), or null for none
	 * @param starts   the slots' starts
	 */
	void setForecast(double[] outdoorC, double[] ghiWm2, double[][] zoneHeatW, List<Instant> starts) {
		this.outdoorForecastC = outdoorC.clone();
		this.ghiForecast = ghiWm2.clone();
		this.zoneHeatForecastW = zoneHeatW;
		this.starts = List.copyOf(starts);
	}

	/**
	 * A zone's physics. With a solar area its sun enters as the sol-air
	 * temperature (outdoor + sun / H), so the zone model keeps constant gains;
	 * the heat pump's COP stays on the real outdoor temperature. Free heat (solar
	 * collectors) enters the same way.
	 */
	private ZonePhysicsConfig physics(Scenario.HeatZone zone, double[] outdoorC, double[] ghiWm2, double[] heatW) {
		var effective = new double[outdoorC.length];
		for (var i = 0; i < outdoorC.length; i++) {
			effective[i] = zone.effectiveOutdoorC(outdoorC[i], i < ghiWm2.length ? ghiWm2[i] : Double.NaN,
					heatW != null && i < heatW.length ? heatW[i] : 0);
		}
		return new ZonePhysicsConfig(true, zone.capacityKwhPerK(), zone.heatLossWPerK(), zone.emitterW(),
				zone.emitterW(), zone.minC(), zone.maxC(), Efficiency.parse("", ""), effective, zone.gainsW(), 1,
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
			var physics = this.physics(zone, this.outdoorForecastC, this.ghiForecast,
					this.zoneHeatForecastW == null ? null : this.zoneHeatForecastW[z]);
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
	 * @param ghiWm2   the actual global irradiance, in W/m², NaN for none
	 * @param zoneHeatW the free heat per zone (W), or null for none
	 * @param buyEurPerKwh the actual electricity price
	 * @return what happened
	 */
	Executed execute(int slot, Instant start, double outdoorC, double ghiWm2, double[] zoneHeatW,
			double buyEurPerKwh) {
		var config = this.heatPump.config();
		var hybrid = config.hybrid();
		var copNormal = config.cop(Circuit.SPACE_HEATING, outdoorC, false);
		var gasOnly = config.gasOnly(outdoorC, buyEurPerKwh, copNormal);
		var heatPumpW = gasOnly ? 0 : config.maxHeatW(outdoorC);
		var boilerW = hybrid != null ? hybrid.boilerHeatW() : 0;
		var zones = this.heatPump.zones();
		// What the heat pump (and a hybrid's boiler) can't hold at this outdoor temperature: the
		// zones' loss at their targets minus the gains. A backup heater that waits covers only that.
		var steadyW = 0.0;
		for (var z = 0; z < zones.size(); z++) {
			var zone = zones.get(z);
			steadyW += Math.max(0, zone.heatLossWPerK() * (zone.schedule().targetC(start, this.zoneId) - outdoorC)
					- zone.gainsW(ghiWm2) - (zoneHeatW == null ? 0 : zoneHeatW[z]));
		}
		var shortfallW = Math.max(0, steadyW - heatPumpW - boilerW);
		var backups = this.heatPump.backups();
		var backupAvailableW = new double[backups.size()];
		var backupW = 0.0;
		for (var i = 0; i < backups.size(); i++) {
			var b = backups.get(i);
			backupAvailableW[i] = b.recovery() ? b.heatW() : Math.min(b.heatW(), shortfallW);
			if (!b.recovery()) {
				shortfallW -= backupAvailableW[i];
			}
			backupW += backupAvailableW[i];
		}
		var n = zones.size();
		var modes = new ComfortZoneMode[n];
		var setpoints = new Double[n];
		var physics = new ZonePhysics[n];
		var needW = new double[n];
		for (var z = 0; z < n; z++) {
			var zone = zones.get(z);
			if (this.dumb || this.lastZonePlans == null) {
				modes[z] = ComfortZoneMode.ON;
				setpoints[z] = zone.schedule().targetC(start, this.zoneId);
			} else {
				modes[z] = this.lastZonePlans[z][0].plan().slots().get(slot).mode();
				setpoints[z] = this.planning[z].setpointFor(modes[z], slot);
			}
			physics[z] = new ZonePhysics(this.physics(zone, new double[] { outdoorC }, new double[] { ghiWm2 },
					zoneHeatW == null ? null : new double[] { zoneHeatW[z] }));
			// What the zone would take without a limit (its emitters still limit it).
			needW[z] = physics[z].apply(this.roomC[z], modes[z], 0, Double.MAX_VALUE, setpoints[z]).energyUsedWh()
					/ this.slotHours;
		}
		// Not enough heat: by priority (the house before a pool), within a priority every zone the
		// same share of its need. Pre-heating (BOOST) only with the heat pump, never with the boiler
		// or a backup heater.
		var allowed = new double[n];
		var leftTotalW = heatPumpW + boilerW + backupW;
		var leftHeatPumpW = heatPumpW;
		var priorities = zones.stream().mapToInt(Scenario.HeatZone::priority).distinct().sorted().toArray();
		for (var p : priorities) {
			var normal = 0.0;
			var boosting = 0.0;
			for (var z = 0; z < n; z++) {
				if (zones.get(z).priority() == p) {
					if (modes[z].isBoost()) {
						boosting += needW[z];
					} else {
						normal += needW[z];
					}
				}
			}
			var share = Math.min(1, leftTotalW / Math.max(1e-9, normal + boosting));
			var boostShare = Math.min(share, leftHeatPumpW / Math.max(1e-9, boosting));
			for (var z = 0; z < n; z++) {
				if (zones.get(z).priority() == p) {
					allowed[z] = needW[z] * (modes[z].isBoost() ? boostShare : share);
				}
			}
			leftTotalW = Math.max(0, leftTotalW - normal * share - boosting * boostShare);
			leftHeatPumpW = Math.max(0, leftHeatPumpW - boosting * boostShare);
		}
		var normalW = 0.0;
		var boostW = 0.0;
		String mode = null;
		for (var z = 0; z < n; z++) {
			var boost = modes[z].isBoost();
			var allowedW = allowed[z];
			var result = physics[z].apply(this.roomC[z], modes[z], 0, allowedW, setpoints[z]);
			var heatW = result.energyUsedWh() / this.slotHours;
			if (boost) {
				boostW += heatW;
			} else {
				normalW += heatW;
			}
			this.roomC[z] = result.nextState();
			this.priorMode[z] = modes[z];
			var target = zones.get(z).schedule().targetC(start, this.zoneId);
			if (zones.get(z).countsComfort()) {
				this.comfortKh += Math.max(0, target - this.roomC[z]) * this.slotHours;
			}
			if (z == 0) {
				mode = modes[z].name();
			}
		}
		// Who delivers it: the heat pump (BOOST first), then a hybrid's boiler, then the backup heaters.
		var heatW = normalW + boostW;
		var fromHeatPumpW = Math.min(heatW, heatPumpW);
		var normalFromHeatPumpW = Math.max(0, fromHeatPumpW - boostW);
		final var heatPumpElectricW = gasOnly ? 0
				: boostW / config.cop(Circuit.SPACE_HEATING, outdoorC, true) + normalFromHeatPumpW / copNormal;
		var leftW = heatW - fromHeatPumpW;
		var gasHeatW = Math.min(leftW, boilerW);
		leftW -= gasHeatW;
		var backupElectricW = 0.0;
		for (var i = 0; i < backups.size(); i++) {
			var w = Math.min(leftW, backupAvailableW[i]);
			backupElectricW += w / Math.max(0.01, backups.get(i).efficiency());
			leftW -= w;
		}
		this.backupKwh += backupElectricW * this.slotHours / 1000;
		var electricW = heatPumpElectricW + backupElectricW;
		this.priorHeatPumpMode = heatPumpElectricW <= 0 ? HeatPumpMode.BLOCKED
				: boostW > 0 ? HeatPumpMode.BOOST : HeatPumpMode.NORMAL;
		var gasKwh = hybrid == null ? 0 : gasHeatW * this.slotHours / 1000 / hybrid.boilerEfficiency();
		var gasEur = hybrid == null ? 0 : gasKwh * hybrid.gasEurPerKwh();
		return new Executed(electricW, heatW, gasKwh, gasEur, this.roomC[0], mode);
	}

	/**
	 * The backup heaters' electricity so far.
	 *
	 * @return kWh
	 */
	double backupKwh() {
		return this.backupKwh;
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
	 * @param electricW the heat pump's and its backup heaters' power, in W
	 * @param heatW     the heat delivered, in W
	 * @param gasKwh    the boiler's gas, in kWh
	 * @param gasEur    its cost
	 * @param roomC     the first zone's temperature at the end, in °C
	 * @param zoneMode  the first zone's mode
	 */
	record Executed(double electricW, double heatW, double gasKwh, double gasEur, double roomC, String zoneMode) {
	}
}
