package io.openems.edge.scheduling.simulator;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import io.openems.edge.scheduling.planning.DpArbitration;
import io.openems.edge.scheduling.planning.GridRoom;
import io.openems.edge.scheduling.planning.LoadForecast;
import io.openems.edge.scheduling.planning.PhaseGuard;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.PlanningException;
import io.openems.edge.scheduling.planning.battery.BatteryMode;

/**
 * The quarter-hour loop. Every quarter it plans the horizon ahead exactly as
 * the DP Controller on the Pi does (same arbitration, same resource
 * planning), with what the planner could know at that moment: day-ahead
 * prices, a consumption forecast from the past, a PV forecast. It then
 * executes only that quarter, against the actual consumption and production,
 * and carries the state (SoC, modes) on to the next quarter.
 *
 * <p>
 * Two references run along on the same profiles: the site without battery
 * (and without curtailment), and the battery doing plain self-consumption
 * (always ON: charge from surplus, discharge into shortfall). In both the car
 * charges uncontrolled: full power from plug-in until its target.
 */
public final class Simulation {

	private final Scenario scenario;

	/**
	 * Creates a simulation.
	 *
	 * @param scenario the scenario
	 */
	public Simulation(Scenario scenario) {
		this.scenario = scenario;
		var ph = scenario.grid().phases();
		this.phases = ph != null && ph.count() == 3 ? ph : null;
		// The steered resources' phase shares: the room per phase (GridRoom, shared with the controller).
		var steered = new ArrayList<double[]>();
		if (this.phases != null) {
			if (scenario.ev() != null && scenario.ev().controlled()) {
				steered.add(this.phases.ev());
			}
			if (scenario.heatPump() != null && scenario.heatPump().controlled()) {
				steered.add(this.phases.heatPump());
			}
			if (scenario.battery() != null && !scenario.battery().selfConsumption()) {
				steered.add(this.phases.battery());
			}
		}
		this.room = new GridRoom(scenario.grid().importCapacityW(), scenario.grid().exportCapacityW(),
				steered.toArray(double[][]::new));
	}

	/**
	 * One simulated quarter.
	 *
	 * @param start          the start of the quarter
	 * @param loadW          the actual consumption, in W
	 * @param pvAvailableW   what PV could have produced, in W
	 * @param pvW            what PV produced, in W
	 * @param pvMode         PV's planned mode, or null
	 * @param batteryW       the battery's power, charge-positive, in W
	 * @param batteryMode    the battery's planned mode, or null
	 * @param soc            the SoC at the end of the quarter, or NaN
	 * @param gridW          the grid power, import-positive, in W
	 * @param buyEurPerKwh   the buy price
	 * @param sellEurPerKwh  the sell price
	 * @param costEur        the energy cost of the quarter (negative:
	 *                           revenue)
	 * @param degradationEur the battery's wear cost
	 * @param plannedGridW   the grid power the plan expected for this quarter
	 * @param rounds         the arbitration rounds used
	 * @param refNoBatteryGridW   the reference without battery: grid power
	 * @param refNoBatteryCostEur the reference without battery: cost
	 * @param refSelfGridW        the self-consumption reference: grid power
	 * @param refSelfCostEur      the self-consumption reference: energy
	 *                                cost
	 * @param refSelfWearEur      the self-consumption reference: the
	 *                                battery's wear cost
	 * @param refSelfSoc          the self-consumption reference: SoC
	 * @param evW                 the car's charging power, in W
	 * @param evMode              the car's mode, or null without a car
	 * @param evSoc               the car's SoC, or NaN without a car
	 * @param refEvW              the references: the car's uncontrolled
	 *                                charging power, in W
	 * @param heatPumpW           the heat pump's power (with its backup
	 *                                heaters), in W
	 * @param heatW               the heat it (and a hybrid's boiler)
	 *                                delivered, in W
	 * @param gasEur              the boiler's gas cost
	 * @param roomC               the (first) zone's temperature, or NaN
	 * @param zoneMode            the (first) zone's mode, or null
	 * @param refHeatPumpW        the references (thermostat): the heat
	 *                                pump's power, in W
	 * @param refGasEur           the references: the gas cost
	 * @param refRoomC            the references: the zone's temperature
	 * @param outdoorC            the outdoor temperature, or NaN
	 * @param peakExtraW          the consumption's peak above its average
	 *                                within the quarter (Slot.loadPeakW), in W:
	 *                                the grid's peak is gridW plus this
	 */
	public record Quarter(Instant start, double loadW, double pvAvailableW, double pvW, String pvMode,
			double batteryW, String batteryMode, double soc, double gridW, double buyEurPerKwh,
			double sellEurPerKwh, double costEur, double degradationEur, double plannedGridW, int rounds,
			double refNoBatteryGridW, double refNoBatteryCostEur, double refSelfGridW, double refSelfCostEur,
			double refSelfWearEur, double refSelfSoc, double evW, String evMode, double evSoc, double refEvW,
			double heatPumpW, double heatW, double gasEur, double roomC, String zoneMode, double refHeatPumpW,
			double refGasEur, double refRoomC, double outdoorC, double peakExtraW) {
	}

	/**
	 * Runs the simulation.
	 *
	 * @return one record per quarter
	 * @throws PlanningException if a resource cannot plan
	 */
	public List<Quarter> run() throws PlanningException {
		var sc = this.scenario;
		final var slots = sc.slots();
		var battery = sc.battery() == null ? null : new SimBattery(sc.battery(), sc.slotHours());
		final var selfBattery = sc.battery() == null ? null : new SimBattery(sc.battery(), sc.slotHours());
		var pv = sc.pv() == null ? null : new SimPv(sc.pv());
		var ev = sc.ev() == null ? null : new SimEv(sc.ev(), !sc.ev().controlled(), sc.slotHours());
		final var refEv = sc.ev() == null ? null : new SimEv(sc.ev(), true, sc.slotHours());
		var heatPump = sc.heatPump() == null ? null
				: new SimHeatPump(sc.heatPump(), sc.zone(), sc.slotHours(), !sc.heatPump().controlled());
		final var refHeatPump = sc.heatPump() == null ? null
				: new SimHeatPump(sc.heatPump(), sc.zone(), sc.slotHours(), true);
		var resources = new ArrayList<PlanableResource>();
		if (pv != null) {
			resources.add(pv);
		}
		if (ev != null && sc.ev().controlled()) {
			resources.add(ev);
		}
		if (heatPump != null && sc.heatPump().controlled()) {
			resources.add(heatPump);
		}
		final var batteryPlanned = battery != null && !sc.battery().selfConsumption();
		if (batteryPlanned) {
			resources.add(battery);
		}

		final var daily = sc.planning().replan() == Scenario.Replan.DAILY;
		var out = new ArrayList<Quarter>();
		DpArbitration.Result result = null;
		double[] baseLoadW = null;
		double[][] basePhaseW = null;
		// The current quarter's index in the last plan, and the plan's length.
		var k = 0;
		var planLength = 0;
		for (var t = 0; t < slots.size(); t++) {
			final var now = slots.get(t);
			if (ev != null) {
				ev.update(now.start());
				refEv.update(now.start());
			}
			k++;
			var replan = !daily || result == null || k >= planLength || this.isReplanTime(t)
					|| ev != null && ev.sessionChanged();
			if (replan) {
				var horizon = daily ? this.dailyHorizon(t) : Math.min(sc.planning().horizonSlots(), slots.size() - t);
				basePhaseW = this.loadForecastVectors(t, horizon);
				baseLoadW = new double[horizon];
				for (var h = 0; h < horizon; h++) {
					baseLoadW[h] = basePhaseW[h][0];
				}
				var spot = this.knownSpot(t, horizon);
				var buy = new double[horizon];
				var sell = new double[horizon];
				var importW = new double[horizon];
				var exportW = new double[horizon];
				for (var h = 0; h < horizon; h++) {
					buy[h] = sc.tariff().buy().apply(spot[h]);
					sell[h] = sc.tariff().sell().apply(spot[h]);
					// A known peak within the slot (a sauna's habit) keeps its room free; per phase
					// the tightest phase's room (GridRoom, shared with the controller).
					var slot = slots.get(t + h);
					// the forecast's spread over the phases (LoadForecast, shared with the controller)
					var v = basePhaseW[h];
					importW[h] = this.room.importRoomW(baseLoadW[h], slot.peakExtraW(), new double[] { v[1], v[2], v[3] },
							slot.peakPhaseW());
					exportW[h] = this.room.exportRoomW(baseLoadW[h]);
				}
				if (pv != null) {
					pv.setForecast(this.pvForecast(t, horizon));
				}
				if (heatPump != null) {
					heatPump.setForecast(this.outdoorForecast(t, horizon), this.ghi(t, horizon),
							this.zoneHeat(t, horizon), slots.subList(t, t + horizon).stream().map(Scenario.Slot::start).toList());
				}
				if (!resources.isEmpty()) {
					result = DpArbitration.runDetailed(resources, buy, sell, importW, exportW, baseLoadW,
							sc.planning().maxRounds(), sc.planning().convergenceThresholdFraction(),
							sc.slotHours());
				}
				k = 0;
				planLength = horizon;
			}

			// Execute this quarter with the actual values and actual prices.
			final var actualBuy = sc.tariff().buy().apply(now.spotEurPerKwh());
			final var actualSell = sc.tariff().sell().apply(now.spotEurPerKwh());
			var pvAvailableW = sc.pv() == null ? 0 : Math.max(0, Math.min(now.pvW(), sc.pv().inverterRatedW()));

			var pvW = pvAvailableW;
			String pvMode = null;
			if (pv != null && result != null) {
				var executed = pv.execute(result.budget().get(SimPv.ID)[k], now.pvW(), k);
				pvW = executed.producedW();
				pvMode = executed.mode().name();
			}
			var heatPumpW = 0.0;
			var heatW = 0.0;
			var gasEur = 0.0;
			var roomC = Double.NaN;
			String zoneMode = null;
			var refHeatPumpW = 0.0;
			var refGasEur = 0.0;
			var refRoomC = Double.NaN;
			if (heatPump != null) {
				var ghiWm2 = now.ghiWm2() == null ? Double.NaN : now.ghiWm2();
				var zoneHeatW = this.zoneHeatNow(now);
				var executed = heatPump.execute(k, now.start(), now.outdoorC(), ghiWm2, zoneHeatW, actualBuy);
				heatPumpW = executed.electricW();
				heatW = executed.heatW();
				gasEur = executed.gasEur();
				roomC = executed.roomC();
				zoneMode = executed.zoneMode();
				var ref = refHeatPump.execute(k, now.start(), now.outdoorC(), ghiWm2, zoneHeatW, actualBuy);
				refHeatPumpW = ref.electricW();
				refGasEur = ref.gasEur();
				refRoomC = ref.roomC();
				this.heatPumpTotals = new HeatPumpTotals(heatPump.comfortKh(), refHeatPump.comfortKh(), heatPump.backupKwh(),
						refHeatPump.backupKwh());
			}
			// The phases (2026-12-30): what each phase carries before the steered car and battery;
			// the guard (shared with the controller) keeps every phase below the main fuse.
			final var guard = new PhaseGuard(this.room, this.phases == null ? null
					: GridRoom.phaseLoad(now.loadW(), now.loadPhaseW(), now.peakExtraW(), now.peakPhaseW()));
			if (guard.active()) {
				guard.add(heatPumpW, this.phases.heatPump());
				guard.add(-pvW, this.phases.pv());
			}
			var evW = 0.0;
			String evMode = null;
			var evSoc = Double.NaN;
			var refEvW = 0.0;
			if (ev != null) {
				var executed = ev.execute(k, guard.active() && sc.ev().controlled()
						? guard.maxFor(this.phases.ev())
						: Double.MAX_VALUE);
				evW = executed.powerW();
				evMode = executed.mode() == null ? null : executed.mode().name();
				evSoc = executed.soc();
				refEvW = refEv.execute(k).powerW();
				if (guard.active()) {
					guard.add(evW, this.phases.ev());
				}
			}
			var batteryW = 0.0;
			var degradation = 0.0;
			String batteryMode = null;
			var soc = Double.NaN;
			if (battery != null) {
				var residualW = now.loadW() - pvW + evW + heatPumpW;
				var limitW = sc.grid().importCapacityW() - now.peakExtraW();
				if (guard.active() && batteryPlanned) {
					limitW = Math.min(limitW, residualW + guard.maxFor(this.phases.battery()));
				}
				var executed = batteryPlanned ? battery.execute(residualW, k, limitW) : battery.step(BatteryMode.ON, residualW);
				batteryW = executed.chargeW();
				// The peak reserve (PeakReserve, shared with the controller): the guard's discharge
				// for a phase above its fuse, else refilling within the room left.
				if (guard.active() && batteryPlanned) {
					batteryW += battery.peakReserve(batteryW, guard.excessFor(this.phases.battery()),
							guard.maxFor(this.phases.battery()));
				}
				degradation = executed.degradationEur();
				batteryMode = executed.mode().name();
				soc = battery.soc();
			}
			var gridW = now.loadW() - pvW + evW + heatPumpW + batteryW;
			var plannedGridW = baseLoadW[k];
			if (result != null) {
				for (var plan : result.plans().values()) {
					plannedGridW += plan.powerPerSlotW()[k];
				}
			}

			// References on the same quarter.
			var refNoBatteryGridW = now.loadW() - pvAvailableW + refEvW + refHeatPumpW;
			var refSelfGridW = refNoBatteryGridW;
			var refSelfWear = 0.0;
			var refSelfSoc = Double.NaN;
			if (selfBattery != null) {
				var executed = selfBattery.step(BatteryMode.ON, refNoBatteryGridW);
				refSelfGridW += executed.chargeW();
				refSelfWear = executed.degradationEur();
				refSelfSoc = selfBattery.soc();
			}

			out.add(new Quarter(now.start(), now.loadW(), pvAvailableW, pvW, pvMode, batteryW, batteryMode, soc,
					gridW, actualBuy, actualSell, this.cost(gridW, actualBuy, actualSell), degradation, plannedGridW,
					result == null ? 0 : result.rounds(), refNoBatteryGridW,
					this.cost(refNoBatteryGridW, actualBuy, actualSell), refSelfGridW,
					this.cost(refSelfGridW, actualBuy, actualSell), refSelfWear, refSelfSoc, evW, evMode, evSoc, refEvW,
					heatPumpW, heatW, gasEur, roomC, zoneMode, refHeatPumpW, refGasEur, refRoomC,
					now.outdoorC() == null ? Double.NaN : now.outdoorC(), now.peakExtraW()));
		}
		this.batteryLimitedKwh = battery == null ? 0 : battery.limitedKwh();
		this.peakShavedKwh = battery == null ? 0 : battery.shavedKwh();
		this.peakUncoveredHours = battery == null ? 0 : battery.uncoveredSlots() * sc.slotHours();
		if (ev != null) {
			this.evTotals = new EvTotals(ev.chargedKwh(), ev.shortfallKwh(), refEv.chargedKwh(),
					refEv.shortfallKwh());
		}
		return out;
	}

	private EvTotals evTotals;
	private double batteryLimitedKwh;
	private double peakShavedKwh;
	private double peakUncoveredHours;

	/** The energy the battery's peak reserve delivered for the fuse, in kWh. */
	public double peakShavedKwh() {
		return this.peakShavedKwh;
	}

	/** The hours in which a phase stayed above its fuse although the battery has a peak reserve. */
	public double peakUncoveredHours() {
		return this.peakUncoveredHours;
	}

	/** The phases on a three-phase connection, or null (then only the total). */
	private final Scenario.Phases phases;

	/** The connection's room for the steered resources (shared with the controller). */
	private final GridRoom room;

	/**
	 * The battery's charging cut back by the grid connection over the last run.
	 *
	 * @return kWh at the grid side
	 */
	public double batteryLimitedKwh() {
		return this.batteryLimitedKwh;
	}
	private HeatPumpTotals heatPumpTotals;

	/**
	 * The heat pump's comfort over the last run.
	 *
	 * @param comfortKh    EMS: degree hours below the targets
	 * @param refComfortKh thermostat: degree hours below the targets
	 * @param backupKwh    EMS: the backup heaters' electricity
	 * @param refBackupKwh thermostat: the backup heaters' electricity
	 */
	public record HeatPumpTotals(double comfortKh, double refComfortKh, double backupKwh, double refBackupKwh) {
	}

	/**
	 * The heat pump's comfort over the last run.
	 *
	 * @return the totals, or null without a heat pump
	 */
	public HeatPumpTotals heatPumpTotals() {
		return this.heatPumpTotals;
	}

	/**
	 * The car's totals of the last run.
	 *
	 * @param chargedKwh       EMS: charged from the grid side
	 * @param shortfallKwh     EMS: short of the targets at the departures
	 * @param refChargedKwh    uncontrolled: charged
	 * @param refShortfallKwh  uncontrolled: short of the targets
	 */
	public record EvTotals(double chargedKwh, double shortfallKwh, double refChargedKwh, double refShortfallKwh) {
	}

	/**
	 * The car's totals of the last run.
	 *
	 * @return the totals, or null without a car
	 */
	public EvTotals evTotals() {
		return this.evTotals;
	}

	/**
	 * Whether quarter {@code t} starts the daily planning hour.
	 *
	 * @param t the quarter's index
	 * @return true at the replan hour's first quarter
	 */
	private boolean isReplanTime(int t) {
		var local = this.scenario.slots().get(t).start().atZone(this.scenario.zone());
		return local.getHour() == this.scenario.planning().replanHourLocal() && local.getMinute() == 0;
	}

	/**
	 * Planning once a day: the horizon up to the end of the known day-ahead
	 * prices (tomorrow's end from the replan hour on, else today's), and at
	 * least until the next replan.
	 *
	 * @param t the quarter's index
	 * @return the number of quarters to plan
	 */
	private int dailyHorizon(int t) {
		var sc = this.scenario;
		var slots = sc.slots();
		var local = slots.get(t).start().atZone(sc.zone());
		var days = local.getHour() >= sc.planning().replanHourLocal() ? 2 : 1;
		var end = local.toLocalDate().plusDays(days).atStartOfDay(sc.zone()).toInstant();
		var n = 0;
		while (t + n < slots.size() && slots.get(t + n).start().isBefore(end)) {
			n++;
		}
		return Math.max(1, n);
	}

	private double cost(double gridW, double buy, double sell) {
		var kwh = gridW * this.scenario.slotHours() / 1000;
		return kwh * (kwh >= 0 ? buy : sell);
	}

	/**
	 * The spot prices the planner knows at quarter {@code t}: with day-ahead
	 * knowledge, today's until 13:00 local and tomorrow's as well after; the
	 * rest gets the fallback price.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return one value per quarter of the horizon
	 */
	double[] knownSpot(int t, int horizon) {
		var sc = this.scenario;
		final var slots = sc.slots();
		var now = slots.get(t).start();
		Instant knownUntil;
		if (sc.tariff().knowledge() == Scenario.PriceKnowledge.PERFECT) {
			knownUntil = Instant.MAX;
		} else {
			var local = now.atZone(sc.zone());
			var days = local.getHour() >= 13 ? 2 : 1;
			knownUntil = local.toLocalDate().plusDays(days).atStartOfDay(sc.zone()).toInstant();
		}
		var out = new double[horizon];
		var sum = 0.0;
		var known = 0;
		for (var h = 0; h < horizon; h++) {
			var slot = slots.get(t + h);
			if (slot.start().isBefore(knownUntil)) {
				out[h] = slot.spotEurPerKwh();
				sum += out[h];
				known++;
			} else {
				out[h] = Double.NaN;
			}
		}
		var fallback = sc.tariff().fallbackSpotEurPerKwh() != null ? sc.tariff().fallbackSpotEurPerKwh()
				: known > 0 ? sum / known : 0;
		for (var h = 0; h < horizon; h++) {
			if (Double.isNaN(out[h])) {
				out[h] = fallback;
			}
		}
		return out;
	}

	/**
	 * The consumption forecast at quarter {@code t}: only from what has
	 * already happened (the same quarter of earlier days), unless the
	 * scenario asks for a perfect or a flat forecast.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return one value per quarter of the horizon
	 */
	double[] loadForecast(int t, int horizon) {
		var v = this.loadForecastVectors(t, horizon);
		var out = new double[horizon];
		for (var h = 0; h < horizon; h++) {
			out[h] = v[h][0];
		}
		return out;
	}

	/**
	 * The base load forecast per slot as {@code [total, l1, l2, l3]}: with
	 * previous days the average of the same quarter on those days
	 * ({@link LoadForecast}, shared with the controller), its phases too.
	 */
	double[][] loadForecastVectors(int t, int horizon) {
		var sc = this.scenario;
		final var slots = sc.slots();
		var planning = sc.planning();
		var out = new double[horizon][];
		for (var h = 0; h < horizon; h++) {
			final var target = t + h;
			out[h] = switch (planning.loadForecast()) {
			case PERFECT -> LoadForecast.vector(slots.get(target).loadW(), slots.get(target).loadPhaseW());
			case FLAT -> LoadForecast.vector(planning.flatLoadW(), null);
			case PREVIOUS_DAYS -> {
				var avg = LoadForecast.previousDays(d -> {
					var i = target - d * this.slotsPerDay();
					return i >= 0 && i < t ? LoadForecast.vector(slots.get(i).loadW(), slots.get(i).loadPhaseW()) : null;
				}, planning.loadForecastDays());
				yield avg != null ? avg : LoadForecast.vector(planning.flatLoadW(), null);
			}
			};
		}
		return out;
	}

	private int slotsPerDay() {
		var slots = this.scenario.slots();
		if (slots.size() < 2) {
			return 96;
		}
		var seconds = java.time.Duration.between(slots.get(0).start(), slots.get(1).start()).getSeconds();
		return (int) Math.round(86_400.0 / seconds);
	}

	/**
	 * The free heat per heat zone (solar collectors) at quarter {@code t}, perfect
	 * forecast.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return per zone one value per quarter, or null when no slot has any
	 */
	double[][] zoneHeat(int t, int horizon) {
		var zones = this.scenario.heatPump().zones();
		var slots = this.scenario.slots();
		double[][] out = null;
		for (var h = 0; h < horizon; h++) {
			var s = slots.get(t + h);
			if (s.zoneHeatW() == null) {
				continue;
			}
			if (out == null) {
				out = new double[zones.size()][horizon];
			}
			for (var z = 0; z < zones.size(); z++) {
				out[z][h] = s.zoneHeatW(zones.get(z).id());
			}
		}
		return out;
	}

	private double[] zoneHeatNow(Scenario.Slot s) {
		if (s.zoneHeatW() == null) {
			return null;
		}
		var zones = this.scenario.heatPump().zones();
		var out = new double[zones.size()];
		for (var z = 0; z < zones.size(); z++) {
			out[z] = s.zoneHeatW(zones.get(z).id());
		}
		return out;
	}

	/**
	 * The global irradiance at quarter {@code t} (the sun on a zone, perfect
	 * forecast), NaN where the slot has none.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return one value per quarter of the horizon
	 */
		double[] ghi(int t, int horizon) {
		var out = new double[horizon];
		for (var h = 0; h < horizon; h++) {
			var g = this.scenario.slots().get(t + h).ghiWm2();
			out[h] = g == null ? Double.NaN : g;
		}
		return out;
	}

	/**
	 * The outdoor temperature forecast at quarter {@code t}: the slots'
	 * forecast column where there is one, else the actual.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return one value per quarter of the horizon
	 */
	double[] outdoorForecast(int t, int horizon) {
		var out = new double[horizon];
		for (var h = 0; h < horizon; h++) {
			var slot = this.scenario.slots().get(t + h);
			out[h] = slot.outdoorForecastC() != null ? slot.outdoorForecastC()
					: slot.outdoorC() != null ? slot.outdoorC() : 10;
		}
		return out;
	}

	/**
	 * The PV forecast at quarter {@code t}.
	 *
	 * @param t       the current quarter's index
	 * @param horizon the number of quarters planned
	 * @return one value per quarter of the horizon
	 */
	double[] pvForecast(int t, int horizon) {
		var sc = this.scenario;
		var out = new double[horizon];
		for (var h = 0; h < horizon; h++) {
			var slot = sc.slots().get(t + h);
			out[h] = sc.planning().pvForecast() == Scenario.PvForecast.COLUMN && slot.pvForecastW() != null
					? slot.pvForecastW()
					: slot.pvW();
		}
		return out;
	}
}
