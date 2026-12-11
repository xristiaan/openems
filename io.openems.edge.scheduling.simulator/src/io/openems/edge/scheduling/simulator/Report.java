package io.openems.edge.scheduling.simulator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

import com.google.gson.GsonBuilder;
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

		var ems = totals(kwh, quarters, Simulation.Quarter::gridW, Simulation.Quarter::costEur,
				Simulation.Quarter::degradationEur);
		var noBattery = totals(kwh, quarters, Simulation.Quarter::refNoBatteryGridW,
				Simulation.Quarter::refNoBatteryCostEur, q -> 0);
		var self = totals(kwh, quarters, Simulation.Quarter::refSelfGridW, Simulation.Quarter::refSelfCostEur,
				Simulation.Quarter::refSelfWearEur);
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

	private static JsonObject totals(double kwh, List<Simulation.Quarter> quarters,
			ToDoubleFunction<Simulation.Quarter> grid,
			ToDoubleFunction<Simulation.Quarter> cost,
			ToDoubleFunction<Simulation.Quarter> wear) {
		var imported = 0.0;
		var exported = 0.0;
		var energy = 0.0;
		var wearing = 0.0;
		var peak = 0.0;
		for (var q : quarters) {
			var g = grid.applyAsDouble(q);
			imported += Math.max(0, g) * kwh;
			exported += Math.max(0, -g) * kwh;
			energy += cost.applyAsDouble(q);
			wearing += wear.applyAsDouble(q);
			peak = Math.max(peak, g);
		}
		var json = new JsonObject();
		json.addProperty("importKwh", round(imported));
		json.addProperty("exportKwh", round(exported));
		json.addProperty("peakImportW", Math.round(peak));
		json.addProperty("energyEur", round(energy));
		json.addProperty("wearEur", round(wearing));
		json.addProperty("totalEur", round(energy + wearing));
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
				+ "evW;evMode;evSoc;refEvW\n");
		for (var q : quarters) {
			csv.append(String.join(";", q.start().toString(), w(q.loadW()), w(q.pvAvailableW()), w(q.pvW()),
					str(q.pvMode()), w(q.batteryW()), str(q.batteryMode()), frac(q.soc()), w(q.gridW()),
					w(q.plannedGridW()), eur(q.buyEurPerKwh()), eur(q.sellEurPerKwh()), eur(q.costEur()),
					eur(q.degradationEur()), String.valueOf(q.rounds()), w(q.refNoBatteryGridW()),
					eur(q.refNoBatteryCostEur()), w(q.refSelfGridW()), eur(q.refSelfCostEur()),
					eur(q.refSelfWearEur()), frac(q.refSelfSoc()), w(q.evW()), str(q.evMode()), frac(q.evSoc()),
					w(q.refEvW()))).append('\n');
		}
		Files.writeString(dir.resolve(baseName + ".csv"), csv, StandardCharsets.UTF_8);
		var gson = new GsonBuilder().setPrettyPrinting().create();
		Files.writeString(dir.resolve(baseName + ".summary.json"), gson.toJson(summary), StandardCharsets.UTF_8);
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
