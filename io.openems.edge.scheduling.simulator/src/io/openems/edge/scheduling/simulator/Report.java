package io.openems.edge.scheduling.simulator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * The simulation's output: a CSV with one row per quarter, and a summary with
 * the totals of the EMS and of both references.
 */
final class Report {


	private Report() {
	}

	/**
	 * The totals.
	 *
	 * @param scenario the scenario
	 * @param quarters the simulated quarters
	 * @return the summary as JSON
	 */
	static JsonObject summary(Scenario scenario, List<Simulation.Quarter> quarters) {
		return summary(scenario, quarters, null);
	}

	/**
	 * The totals, with the car's.
	 *
	 * @param scenario the scenario
	 * @param quarters the simulated quarters
	 * @param ev       the car's totals, or null
	 * @return the summary as JSON
	 */
	static JsonObject summary(Scenario scenario, List<Simulation.Quarter> quarters, Simulation.EvTotals ev) {
		return summary(scenario, quarters, ev, null);
	}

	/**
	 * The totals, with the car's and the heat pump's.
	 *
	 * @param scenario the scenario
	 * @param quarters the simulated quarters
	 * @param ev       the car's totals, or null
	 * @param heatPump the heat pump's comfort, or null
	 * @return the summary as JSON
	 */
	static JsonObject summary(Scenario scenario, List<Simulation.Quarter> quarters, Simulation.EvTotals ev,
			Simulation.HeatPumpTotals heatPump) {
		final var kwh = scenario.slotHours() / 1000;
		var json = new JsonObject();
		json.addProperty("name", scenario.name());
		json.addProperty("from", quarters.get(0).start().toString());
		json.addProperty("to", quarters.get(quarters.size() - 1).start()
				.plusSeconds(Math.round(scenario.slotHours() * 3600)).toString());
		json.addProperty("quarters", quarters.size());

		var load = 0.0;
		var pvAvailable = 0.0;
		var pv = 0.0;
		var charged = 0.0;
		var discharged = 0.0;
		var planError = 0.0;
		for (var q : quarters) {
			load += q.loadW() * kwh;
			pvAvailable += q.pvAvailableW() * kwh;
			pv += q.pvW() * kwh;
			charged += Math.max(0, q.batteryW()) * kwh;
			discharged += Math.max(0, -q.batteryW()) * kwh;
			planError += Math.abs(q.gridW() - q.plannedGridW()) * kwh;
		}
		json.addProperty("loadKwh", round(load));
		json.addProperty("pvAvailableKwh", round(pvAvailable));
		json.addProperty("pvCurtailedKwh", round(pvAvailable - pv));
		json.addProperty("batteryChargedKwh", round(charged));
		json.addProperty("batteryDischargedKwh", round(discharged));
		json.addProperty("planVsActualGridKwh", round(planError));
		if (ev != null) {
			var car = new JsonObject();
			car.addProperty("chargedKwh", round(ev.chargedKwh()));
			car.addProperty("shortfallKwh", round(ev.shortfallKwh()));
			car.addProperty("uncontrolledChargedKwh", round(ev.refChargedKwh()));
			car.addProperty("uncontrolledShortfallKwh", round(ev.refShortfallKwh()));
			json.add("ev", car);
		}
		if (heatPump != null) {
			json.add("heatPump", heatPumpSummary(kwh, quarters, heatPump));
		}

		final var zone = scenario.zone();
		final var limitW = scenario.grid().importCapacityW();
		// The house's use per strategy: the base load, the car and the heat pump as that strategy steers them.
		final ToDoubleFunction<Simulation.Quarter> use = q -> q.loadW() + q.evW() + q.heatPumpW();
		final ToDoubleFunction<Simulation.Quarter> refUse = q -> q.loadW() + q.refEvW() + q.refHeatPumpW();
		final var hasBattery = scenario.battery() != null;
		// Per phase (2026-12-30): the main fuse trips per phase; with the phases known the fuse's
		// figures (hours above, the heaviest day) go by the most loaded phase.
		final var ph = phaseSplit(scenario, quarters);
		final var fuseW = ph != null ? scenario.grid().phaseCapacityW() : limitW;
		var ems = totals(kwh, limitW, quarters, zone, Simulation.Quarter::gridW, Simulation.Quarter::costEur,
				Simulation.Quarter::degradationEur, Simulation.Quarter::gasEur, Simulation.Quarter::pvW, use,
				hasBattery ? Simulation.Quarter::soc : null, fuseW,
				ph == null ? null : ph.of(Simulation.Quarter::gridW, Simulation.Quarter::pvW, Simulation.Quarter::evW,
						Simulation.Quarter::heatPumpW));
		var noBattery = totals(kwh, limitW, quarters, zone, Simulation.Quarter::refNoBatteryGridW,
				Simulation.Quarter::refNoBatteryCostEur, q -> 0, Simulation.Quarter::refGasEur,
				Simulation.Quarter::pvAvailableW, refUse, null, fuseW,
				ph == null ? null : ph.of(Simulation.Quarter::refNoBatteryGridW, Simulation.Quarter::pvAvailableW,
						Simulation.Quarter::refEvW, Simulation.Quarter::refHeatPumpW));
		var self = totals(kwh, limitW, quarters, zone, Simulation.Quarter::refSelfGridW, Simulation.Quarter::refSelfCostEur,
				Simulation.Quarter::refSelfWearEur, Simulation.Quarter::refGasEur, Simulation.Quarter::pvAvailableW,
				refUse, hasBattery ? Simulation.Quarter::refSelfSoc : null, fuseW,
				ph == null ? null : ph.of(Simulation.Quarter::refSelfGridW, Simulation.Quarter::pvAvailableW,
						Simulation.Quarter::refEvW, Simulation.Quarter::refHeatPumpW));
		json.add("ems", ems);
		json.add("referenceNoBattery", noBattery);
		if (scenario.battery() != null) {
			json.add("referenceSelfConsumption", self);
		}
		json.addProperty("savingVsNoBatteryEur",
				round(noBattery.get("totalEur").getAsDouble() - ems.get("totalEur").getAsDouble()));
		if (scenario.battery() != null) {
			json.addProperty("savingVsSelfConsumptionEur",
					round(self.get("totalEur").getAsDouble() - ems.get("totalEur").getAsDouble()));
		}
		return json;
	}

	/** The highest import per phase within a quarter, in W. */
	interface PhasePeak {
		double[] of(int index, Simulation.Quarter q);
	}

	/** Per phase for one strategy: its grid, PV, car and heat pump. */
	interface PhaseSplit {
		PhasePeak of(ToDoubleFunction<Simulation.Quarter> grid, ToDoubleFunction<Simulation.Quarter> pv,
				ToDoubleFunction<Simulation.Quarter> ev, ToDoubleFunction<Simulation.Quarter> heatPump);
	}

	/**
	 * Splits a strategy's grid over the phases: the house's consumption and its
	 * peak as the slot gives them per phase (else evenly), the PV, car and heat pump
	 * by their phase shares, and what is left of the grid (the battery) by the
	 * battery's shares. Null without phases (or on one phase).
	 */
	private static PhaseSplit phaseSplit(Scenario scenario, List<Simulation.Quarter> quarters) {
		var ph = scenario.grid().phases();
		var slots = scenario.slots();
		if (ph == null || ph.count() != 3 || slots.size() != quarters.size()) {
			return null;
		}
		return (grid, pv, ev, heatPump) -> (i, q) -> {
			var slot = slots.get(i);
			var load = q.loadW();
			var extra = q.peakExtraW();
			var gw = grid.applyAsDouble(q);
			var pvW = pv.applyAsDouble(q);
			var evW = ev.applyAsDouble(q);
			var hpW = heatPump.applyAsDouble(q);
			var batteryW = gw - (load - pvW + evW + hpW);
			var ls = slot.loadPhaseW();
			var lsum = ls == null ? 0 : ls[0] + ls[1] + ls[2];
			var ps = slot.peakPhaseW();
			var psum = ps == null ? 0 : ps[0] + ps[1] + ps[2];
			var out = new double[3];
			for (var p = 0; p < 3; p++) {
				var loadShare = lsum > 0 ? ls[p] / lsum : 1.0 / 3;
				var peakShare = psum > 0 ? ps[p] / psum : loadShare;
				out[p] = load * loadShare + extra * peakShare + evW * ph.ev()[p] + hpW * ph.heatPump()[p]
						- pvW * ph.pv()[p] + batteryW * ph.battery()[p];
			}
			return out;
		};
	}

	private static JsonObject totals(double kwh, double limitW, List<Simulation.Quarter> quarters, ZoneId zone,
			ToDoubleFunction<Simulation.Quarter> grid,
			ToDoubleFunction<Simulation.Quarter> cost,
			ToDoubleFunction<Simulation.Quarter> wear, ToDoubleFunction<Simulation.Quarter> gas,
			ToDoubleFunction<Simulation.Quarter> pv, ToDoubleFunction<Simulation.Quarter> use,
			ToDoubleFunction<Simulation.Quarter> soc, double fuseW, PhasePeak phases) {
		var days = new SeasonDays(soc != null, fuseW);
		var phasePeak = new double[3];
		var index = 0;
		// Per calendar month (local time): import, export, PV used and energy costs, for the report.
		var monthImport = new double[12];
		var monthExport = new double[12];
		var monthPv = new double[12];
		var monthEur = new double[12];
		var gasEur = 0.0;
		var imported = 0.0;
		var exported = 0.0;
		var energy = 0.0;
		var wearing = 0.0;
		// The grid's peak: the slot's average plus the consumption's peak within it (a sauna
		// heating up); above: the hours in which that peak goes over the connection.
		var peak = 0.0;
		var aboveHours = 0.0;
		for (var q : quarters) {
			var g = grid.applyAsDouble(q);
			var gPeak = g + q.peakExtraW();
			// what the main fuse sees: the most loaded phase, or the total without phases
			var perPhase = phases == null ? null : phases.of(index++, q);
			var fusePeak = gPeak;
			if (perPhase != null) {
				fusePeak = Math.max(perPhase[0], Math.max(perPhase[1], perPhase[2]));
				for (var p = 0; p < 3; p++) {
					phasePeak[p] = Math.max(phasePeak[p], perPhase[p]);
				}
			}
			var above = fusePeak > fuseW + 1;
			if (above) {
				aboveHours += kwh * 1000;
			}
			imported += Math.max(0, g) * kwh;
			exported += Math.max(0, -g) * kwh;
			energy += cost.applyAsDouble(q);
			wearing += wear.applyAsDouble(q);
			gasEur += gas.applyAsDouble(q);
			peak = Math.max(peak, gPeak);
			var m = q.start().atZone(zone).getMonthValue() - 1;
			monthImport[m] += Math.max(0, g) * kwh;
			monthExport[m] += Math.max(0, -g) * kwh;
			monthPv[m] += pv.applyAsDouble(q) * kwh;
			monthEur[m] += cost.applyAsDouble(q) + gas.applyAsDouble(q);
			days.add(q.start().atZone(zone), kwh, use.applyAsDouble(q), pv.applyAsDouble(q), g, gPeak,
					soc == null ? 0 : soc.applyAsDouble(q), above, fusePeak, perPhase);
		}
		var months = new JsonArray();
		for (var m = 0; m < 12; m++) {
			var month = new JsonObject();
			month.addProperty("importKwh", round(monthImport[m]));
			month.addProperty("exportKwh", round(monthExport[m]));
			month.addProperty("pvKwh", round(monthPv[m]));
			month.addProperty("eur", round(monthEur[m]));
			months.add(month);
		}
		var json = new JsonObject();
		json.addProperty("importKwh", round(imported));
		json.addProperty("exportKwh", round(exported));
		json.addProperty("peakImportW", Math.round(peak));
		json.addProperty("aboveCapacityHours", round(aboveHours));
		if (phases != null) {
			var pp = new JsonArray();
			for (var v : phasePeak) {
				pp.add(Math.round(v));
			}
			json.add("peakPhaseW", pp);
			json.addProperty("fuseW", Math.round(fuseW));
		}
		json.addProperty("energyEur", round(energy));
		json.addProperty("wearEur", round(wearing));
		if (gasEur != 0) {
			json.addProperty("gasEur", round(gasEur));
		}
		json.addProperty("totalEur", round(energy + wearing + gasEur));
		json.add("months", months);
		json.add("days", days.toJson());
		return json;
	}

	/**
	 * The typical day per season (meteorological: winter = Dec-Feb, ...), for the
	 * portal's charts: per local hour of the day the median and a busy value (90th
	 * percentile) of the house's use, the PV and the grid (import positive; with
	 * the 10th percentile, for export, and the highest import with the peak within
	 * the slot), the battery's state of charge (10th, 50th, 90th percentile, %),
	 * and per day on average the energy and the hours above the connection.
	 * For the main fuse (2026-12-30): per season the day whose highest import came
	 * closest to the fuse (with the phases known: the most loaded phase against the
	 * fuse, phaseW per phase) (its highest import per hour, with the peak within
	 * the slot), and how many days stayed below 80 %, reached 80-100 %, 100-145 %
	 * (a fuse holds this for a while) or went above 145 % (it trips within the hour).
	 */
	private static final class SeasonDays {
		private static final String[] SEASONS = { "winter", "spring", "summer", "autumn" };
		private static final int[] SEASON_OF_MONTH = { 0, 0, 1, 1, 1, 2, 2, 2, 3, 3, 3, 0 };
		private final boolean soc;
		@SuppressWarnings("unchecked")
		private final List<double[]>[][] values = new List[4][24];
		private final double[][] energy = new double[4][5];
		private final Set<String>[] dates;
		private final double limitW;
		@SuppressWarnings("unchecked")
		private final Map<String, double[]>[] dayPeaks = new Map[4];
		@SuppressWarnings("unchecked")
		private final Map<String, double[][]>[] dayPhases = new Map[4];

		@SuppressWarnings("unchecked")
		SeasonDays(boolean soc, double limitW) {
			this.soc = soc;
			this.limitW = limitW;
			for (var s = 0; s < 4; s++) {
				this.dayPeaks[s] = new HashMap<>();
				this.dayPhases[s] = new HashMap<>();
			}
			for (var s = 0; s < 4; s++) {
				for (var h = 0; h < 24; h++) {
					this.values[s][h] = new ArrayList<>();
				}
			}
			this.dates = new Set[4];
			for (var s = 0; s < 4; s++) {
				this.dates[s] = new HashSet<>();
			}
		}

		void add(ZonedDateTime t, double kwh, double useW, double pvW, double gridW, double peakW,
				double socFrac, boolean above, double fusePeakW, double[] phaseW) {
			var s = SEASON_OF_MONTH[t.getMonthValue() - 1];
			this.values[s][t.getHour()].add(new double[] { useW, pvW, gridW, peakW, socFrac * 100, fusePeakW });
			if (phaseW != null) {
				var day = this.dayPhases[s].computeIfAbsent(t.toLocalDate().toString(), d -> {
					var a = new double[3][24];
					for (var row : a) {
						Arrays.fill(row, Double.NaN);
					}
					return a;
				});
				for (var p = 0; p < 3; p++) {
					var v = day[p][t.getHour()];
					day[p][t.getHour()] = Double.isNaN(v) ? phaseW[p] : Math.max(v, phaseW[p]);
				}
			}
			this.dates[s].add(t.toLocalDate().toString());
			var hours = this.dayPeaks[s].computeIfAbsent(t.toLocalDate().toString(), d -> {
				var a = new double[24];
				Arrays.fill(a, Double.NaN);
				return a;
			});
			var h = t.getHour();
			hours[h] = Double.isNaN(hours[h]) ? fusePeakW : Math.max(hours[h], fusePeakW);
			var e = this.energy[s];
			e[0] += useW * kwh;
			e[1] += pvW * kwh;
			e[2] += Math.max(0, gridW) * kwh;
			e[3] += Math.max(0, -gridW) * kwh;
			e[4] += above ? kwh * 1000 : 0;
		}

		JsonObject toJson() {
			var json = new JsonObject();
			for (var s = 0; s < 4; s++) {
				var n = this.dates[s].size();
				if (n == 0) {
					continue;
				}
				var season = new JsonObject();
				season.addProperty("days", n);
				var e = this.energy[s];
				season.addProperty("useKwh", round(e[0] / n));
				season.addProperty("pvKwh", round(e[1] / n));
				season.addProperty("importKwh", round(e[2] / n));
				season.addProperty("exportKwh", round(e[3] / n));
				season.addProperty("aboveHours", round(e[4]));
				season.add("useW", this.stats(s, 0, 0.5, 0.9));
				season.add("pvW", this.stats(s, 1, 0.5, 0.9));
				var grid = this.stats(s, 2, 0.1, 0.5, 0.9);
				grid.add("max", this.stats(s, 3, 1.0).get("p100"));
				// what the main fuse sees per hour at most: the most loaded phase (or the total)
				grid.add("fuseMax", this.stats(s, 5, 1.0).get("p100"));
				season.add("gridW", grid);
				if (this.soc) {
					season.add("socPct", this.stats(s, 4, 0.1, 0.5, 0.9));
				}
				this.fuse(s, season);
				json.add(SEASONS[s], season);
			}
			return json;
		}

		private static double dayMax(double[] hours) {
			var m = Double.NEGATIVE_INFINITY;
			for (var v : hours) {
				if (!Double.isNaN(v)) {
					m = Math.max(m, v);
				}
			}
			return m;
		}

		private void fuse(int s, JsonObject season) {
			String worstDate = null;
			double[] worst = null;
			var counts = new int[4];
			var limit = this.limitW > 0 && Double.isFinite(this.limitW);
			for (var entry : this.dayPeaks[s].entrySet()) {
				var m = dayMax(entry.getValue());
				if (worst == null || m > dayMax(worst)
						|| m == dayMax(worst) && entry.getKey().compareTo(worstDate) < 0) {
					worst = entry.getValue();
					worstDate = entry.getKey();
				}
				if (limit) {
					var r = m / this.limitW;
					counts[r < 0.8 ? 0 : r <= 1.0 ? 1 : r <= 1.45 ? 2 : 3]++;
				}
			}
			if (worst == null) {
				return;
			}
			var day = new JsonObject();
			day.addProperty("date", worstDate);
			var peaks = new JsonArray();
			for (var v : worst) {
				if (Double.isNaN(v)) {
					peaks.add(JsonNull.INSTANCE);
				} else {
					peaks.add(Math.round(v));
				}
			}
			day.add("peakW", peaks);
			var phases = this.dayPhases[s].get(worstDate);
			if (phases != null) {
				var rows = new JsonArray();
				for (var row : phases) {
					var a = new JsonArray();
					for (var v : row) {
						if (Double.isNaN(v)) {
							a.add(JsonNull.INSTANCE);
						} else {
							a.add(Math.round(v));
						}
					}
					rows.add(a);
				}
				day.add("phaseW", rows);
			}
			season.add("worstDay", day);
			season.addProperty("fuseW", Math.round(this.limitW));
			if (limit) {
				var c = new JsonArray();
				for (var n : counts) {
					c.add(n);
				}
				season.add("peakDays", c);
			}
		}

		private JsonObject stats(int s, int k, double... ps) {
			var json = new JsonObject();
			var arrays = new JsonArray[ps.length];
			for (var i = 0; i < ps.length; i++) {
				arrays[i] = new JsonArray();
			}
			for (var h = 0; h < 24; h++) {
				var v = this.values[s][h].stream().mapToDouble(x -> x[k]).sorted().toArray();
				for (var i = 0; i < ps.length; i++) {
					if (v.length == 0) {
						arrays[i].add(JsonNull.INSTANCE);
					} else {
						arrays[i].add(Math.round(v[(int) Math.round(ps[i] * (v.length - 1))]));
					}
				}
			}
			for (var i = 0; i < ps.length; i++) {
				json.add("p" + Math.round(ps[i] * 100), arrays[i]);
			}
			return json;
		}
	}

	private static JsonObject heatPumpSummary(double kwh, List<Simulation.Quarter> quarters,
			Simulation.HeatPumpTotals totals) {
		var electric = 0.0;
		var refElectric = 0.0;
		var heat = 0.0;
		var gas = 0.0;
		var refGas = 0.0;
		var minRoom = Double.MAX_VALUE;
		var refMinRoom = Double.MAX_VALUE;
		for (var q : quarters) {
			electric += q.heatPumpW() * kwh;
			refElectric += q.refHeatPumpW() * kwh;
			heat += q.heatW() * kwh;
			gas += q.gasEur();
			refGas += q.refGasEur();
			minRoom = Math.min(minRoom, q.roomC());
			refMinRoom = Math.min(refMinRoom, q.refRoomC());
		}
		var json = new JsonObject();
		json.addProperty("electricKwh", round(electric));
		json.addProperty("heatKwh", round(heat));
		json.addProperty("gasEur", round(gas));
		json.addProperty("backupKwh", round(totals.backupKwh()));
		json.addProperty("comfortDeficitKh", round(totals.comfortKh()));
		json.addProperty("minRoomC", round(minRoom));
		json.addProperty("thermostatElectricKwh", round(refElectric));
		json.addProperty("thermostatGasEur", round(refGas));
		json.addProperty("thermostatBackupKwh", round(totals.refBackupKwh()));
		json.addProperty("thermostatComfortDeficitKh", round(totals.refComfortKh()));
		json.addProperty("thermostatMinRoomC", round(refMinRoom));
		return json;
	}

	/**
	 * Writes the CSV and the summary.
	 *
	 * @param dir      the output directory
	 * @param baseName the file name without extension
	 * @param quarters the simulated quarters
	 * @param summary  the summary
	 * @throws IOException if writing fails
	 */
	static void write(Path dir, String baseName, List<Simulation.Quarter> quarters, JsonObject summary)
			throws IOException {
		Files.createDirectories(dir);
		var csv = new StringBuilder("start;loadW;pvAvailableW;pvW;pvMode;batteryW;batteryMode;soc;gridW;"
				+ "plannedGridW;buyEurPerKwh;sellEurPerKwh;costEur;wearEur;rounds;"
				+ "refNoBatteryGridW;refNoBatteryCostEur;refSelfGridW;refSelfCostEur;refSelfWearEur;refSelfSoc;"
				+ "evW;evMode;evSoc;refEvW;heatPumpW;heatW;gasEur;roomC;zoneMode;refHeatPumpW;refGasEur;refRoomC;"
				+ "outdoorC\n");
		for (var q : quarters) {
			csv.append(String.join(";", q.start().toString(), w(q.loadW()), w(q.pvAvailableW()), w(q.pvW()),
					str(q.pvMode()), w(q.batteryW()), str(q.batteryMode()), frac(q.soc()), w(q.gridW()),
					w(q.plannedGridW()), eur(q.buyEurPerKwh()), eur(q.sellEurPerKwh()), eur(q.costEur()),
					eur(q.degradationEur()), String.valueOf(q.rounds()), w(q.refNoBatteryGridW()),
					eur(q.refNoBatteryCostEur()), w(q.refSelfGridW()), eur(q.refSelfCostEur()),
					eur(q.refSelfWearEur()), frac(q.refSelfSoc()), w(q.evW()), str(q.evMode()), frac(q.evSoc()),
					w(q.refEvW()), w(q.heatPumpW()), w(q.heatW()), eur(q.gasEur()), temp(q.roomC()),
					str(q.zoneMode()), w(q.refHeatPumpW()), eur(q.refGasEur()), temp(q.refRoomC()),
					temp(q.outdoorC()))).append('\n');
		}
		Files.writeString(dir.resolve(baseName + ".csv"), csv, StandardCharsets.UTF_8);
		var gson = new GsonBuilder().setPrettyPrinting().create();
		Files.writeString(dir.resolve(baseName + ".summary.json"), gson.toJson(summary), StandardCharsets.UTF_8);
	}

	private static String temp(double v) {
		return Double.isNaN(v) ? "" : String.format(java.util.Locale.ROOT, "%.2f", v);
	}

	private static String w(double v) {
		return String.valueOf(Math.round(v));
	}

	private static String eur(double v) {
		return String.format(Locale.ROOT, "%.5f", v);
	}

	private static String frac(double v) {
		return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.4f", v);
	}

	private static String str(String v) {
		return v == null ? "" : v;
	}

	private static double round(double v) {
		return Math.round(v * 100) / 100.0;
	}
}
