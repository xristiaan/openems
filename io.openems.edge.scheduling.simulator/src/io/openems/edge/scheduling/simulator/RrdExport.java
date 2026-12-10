package io.openems.edge.scheduling.simulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Locale;

import org.rrd4j.ConsolFun;
import org.rrd4j.core.RrdDb;

/**
 * Exports an OpenEMS Edge's Rrd4j history (copied from
 * {@code /var/lib/openems/rrd4j/rrd4j0} on the Pi) as quarter-hour averages,
 * one CSV column per channel, for building scenarios from measured data.
 *
 * <pre>
 * java -cp simulator.jar io.openems.edge.scheduling.simulator.RrdExport
 *     &lt;rrd4j0 dir&gt; &lt;from&gt; &lt;to&gt; &lt;component/Channel&gt;...
 * </pre>
 *
 * <p>
 * From and to are ISO instants (e.g. {@code 2026-11-06T00:00:00Z}). A
 * quarter's value is the mean of the 5-minute values in it; empty when there
 * are none. Rrd4j keeps power at 5 minutes for 450 days; energy counters only
 * hourly, so export power channels.
 */
public final class RrdExport {

	private static final long QUARTER = 900;

	private RrdExport() {
	}

	/**
	 * Writes the CSV to standard out.
	 *
	 * @param args the rrd4j0 directory, from, to and the channels
	 * @throws IOException if a file cannot be read
	 */
	public static void main(String[] args) throws IOException {
		if (args.length < 4) {
			System.err.println("Usage: RrdExport <rrd4j0 dir> <from> <to> <component/Channel>...");
			System.exit(2);
			return;
		}
		var dir = Path.of(args[0]);
		var from = Instant.parse(args[1]).getEpochSecond();
		var to = Instant.parse(args[2]).getEpochSecond();
		var quarters = (int) ((to - from) / QUARTER);
		var columns = new ArrayList<double[]>();
		var names = new ArrayList<String>();
		for (var i = 3; i < args.length; i++) {
			names.add(args[i]);
			columns.add(quarters(dir.resolve(args[i]), from, quarters));
		}
		var out = new StringBuilder("start;" + String.join(";", names) + "\n");
		for (var q = 0; q < quarters; q++) {
			out.append(Instant.ofEpochSecond(from + q * QUARTER));
			for (var column : columns) {
				out.append(';');
				if (!Double.isNaN(column[q])) {
					out.append(String.format(Locale.ROOT, "%.1f", column[q]));
				}
			}
			out.append('\n');
		}
		System.out.print(out);
	}

	/**
	 * Reads one channel as quarter-hour means.
	 *
	 * @param file     the channel's Rrd4j file
	 * @param from     the first quarter's start, epoch seconds
	 * @param quarters the number of quarters
	 * @return one mean per quarter, NaN where there is no value
	 * @throws IOException if the file cannot be read
	 */
	static double[] quarters(Path file, long from, int quarters) throws IOException {
		var sum = new double[quarters];
		var count = new int[quarters];
		if (Files.exists(file)) {
			try (var db = RrdDb.getBuilder().setPath(file.toString()).readOnly().build()) {
				var fun = hasAverage(db) ? ConsolFun.AVERAGE : ConsolFun.MAX;
				// Rrd4j stamps a value at the END of its step.
				var data = db.createFetchRequest(fun, from, from + quarters * QUARTER, 300).fetchData();
				var timestamps = data.getTimestamps();
				var step = db.getHeader().getStep();
				var values = data.getValues(0);
				for (var i = 0; i < timestamps.length; i++) {
					var q = (int) Math.floorDiv(timestamps[i] - step - from, QUARTER);
					if (q >= 0 && q < quarters && !Double.isNaN(values[i])) {
						sum[q] += values[i];
						count[q]++;
					}
				}
			}
		}
		var out = new double[quarters];
		for (var q = 0; q < quarters; q++) {
			out[q] = count[q] == 0 ? Double.NaN : sum[q] / count[q];
		}
		return out;
	}

	private static boolean hasAverage(RrdDb db) throws IOException {
		for (var i = 0; i < db.getArcCount(); i++) {
			if (db.getArchive(i).getConsolFun() == ConsolFun.AVERAGE) {
				return true;
			}
		}
		return false;
	}
}
