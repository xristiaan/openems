package io.openems.edge.scheduling.simulator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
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
		var ems = totals(kwh, limitW, quarters, zone, Simulation.Quarter::gridW, Simulation.Quarter::costEur,
				Simulation.Quarter::degradationEur, Simulation.Quarter::gasEur, Simulation.Quarter::pvW);
		var noBattery = totals(kwh, limitW, quarters, zone, Simulation.Quarter::refNoBatteryGridW,
				Simulation.Quarter::refNoBatteryCostEur, q -> 0, Simulation.Quarter::refGasEur,
				Simulation.Quarter::pvAvailableW);
		var self = totals(kwh, limitW, quarters, zone, Simulation.Quarter::refSelfGridW, Simulation.Quarter::refSelfCostEur,
				Simulation.Quarter::refSelfWearEur, Simulation.Quarter::refGasEur, Simulation.Quarter::pvAvailableW);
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

	private static JsonObject totals(double kwh, double limitW, List<Simulation.Quarter> quarters, ZoneId zone,
			ToDoubleFunction<Simulation.Quarter> grid,
			ToDoubleFunction<Simulation.Quarter> cost,
			ToDoubleFunction<Simulation.Quarter> wear, ToDoubleFunction<Simulation.Quarter> gas,
			ToDoubleFunction<Simulation.Quarter> pv) {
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
			if (gPeak > limitW + 1) {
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
		json.addProperty("energyEur", round(energy));
		json.addProperty("wearEur", round(wearing));
		if (gasEur != 0) {
			json.addProperty("gasEur", round(gasEur));
		}
		json.addProperty("totalEur", round(energy + wearing + gasEur));
		json.add("months", months);
		return json;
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
