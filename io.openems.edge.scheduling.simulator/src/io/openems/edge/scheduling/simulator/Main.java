package io.openems.edge.scheduling.simulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;

/**
 * Command line: {@code java -jar simulator.jar <scenario.json> [--out <dir>]}.
 * Writes {@code <name>.csv} (one row per quarter) and
 * {@code <name>.summary.json} to the output directory (default: next to the
 * scenario) and prints the summary.
 */
public final class Main {

	private Main() {
	}

	/**
	 * Runs a scenario.
	 *
	 * @param args the scenario file, optionally {@code --out <dir>}
	 * @throws Exception if reading, simulating or writing fails
	 */
	public static void main(String[] args) throws Exception {
		Path input = null;
		Path out = null;
		for (var i = 0; i < args.length; i++) {
			if (args[i].equals("--out") && i + 1 < args.length) {
				out = Path.of(args[++i]);
			} else if (input == null) {
				input = Path.of(args[i]);
			}
		}
		if (input == null) {
			System.err.println("Usage: java -jar simulator.jar <scenario.json> [--out <dir>]");
			System.exit(2);
			return;
		}
		var json = JsonParser.parseString(Files.readString(input, StandardCharsets.UTF_8)).getAsJsonObject();
		var scenario = Scenario.parse(json);
		var started = System.nanoTime();
		var simulation = new Simulation(scenario);
		var quarters = simulation.run();
		var summary = Report.summary(scenario, quarters, simulation.evTotals(), simulation.heatPumpTotals());
		// The grid connection: charging cut back to keep to it, and what still went above it (the
		// car and the heat pump are not cut back).
		var limitW = scenario.grid().importCapacityW();
		var above = quarters.stream().mapToDouble(q -> Math.max(0, q.gridW() - limitW)).sum() * scenario.slotHours() / 1000;
		summary.addProperty("batteryGridLimitedKwh", Math.round(simulation.batteryLimitedKwh() * 100) / 100.0);
		summary.addProperty("peakShavedKwh", Math.round(simulation.peakShavedKwh() * 100) / 100.0);
		summary.addProperty("peakUncoveredHours", Math.round(simulation.peakUncoveredHours() * 100) / 100.0);
		summary.addProperty("importAboveCapacityKwh", Math.round(above * 100) / 100.0);
		summary.addProperty("runSeconds", Math.round((System.nanoTime() - started) / 1e7) / 100.0);

		var dir = out != null ? out : input.toAbsolutePath().getParent();
		var baseName = input.getFileName().toString().replaceFirst("\\.json$", "");
		Report.write(dir, baseName, quarters, summary);
		System.out.println(new GsonBuilder().setPrettyPrinting().create().toJson(summary));
	}
}
