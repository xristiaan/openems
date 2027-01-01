package io.openems.edge.scheduling.planning;

import java.util.function.IntFunction;

/**
 * The forecast of the load the arbitration does not plan (the base load),
 * shared by the controller and the simulator (2027-01-01): per slot the
 * average of the same slot on the previous days, the total and per phase.
 */
public final class LoadForecast {

	private LoadForecast() {
	}

	/**
	 * The average of the same slot on the previous days.
	 *
	 * @param daysAgo the value of the same slot d days ago (d = 1..days): the
	 *                total and L1, L2, L3 in W ({@code [total, l1, l2, l3]}),
	 *                or null when unknown
	 * @param days    how many previous days to average
	 * @return the average {@code [total, l1, l2, l3]}, or null when none of
	 *         the days is known
	 */
	public static double[] previousDays(IntFunction<double[]> daysAgo, int days) {
		double[] sum = null;
		var n = 0;
		for (var d = 1; d <= days; d++) {
			var v = daysAgo.apply(d);
			if (v == null) {
				continue;
			}
			if (sum == null) {
				sum = new double[v.length];
			}
			for (var i = 0; i < v.length; i++) {
				sum[i] += v[i];
			}
			n++;
		}
		if (sum == null) {
			return null;
		}
		for (var i = 0; i < sum.length; i++) {
			sum[i] /= n;
		}
		return sum;
	}

	/**
	 * A load as {@code [total, l1, l2, l3]}: its spread over the phases (any
	 * scale; evenly when unknown) scaled to its total.
	 *
	 * @param totalW the total, in W
	 * @param phaseW its spread over L1, L2, L3, or null
	 * @return the vector
	 */
	public static double[] vector(double totalW, double[] phaseW) {
		var p = GridRoom.phaseLoad(totalW, phaseW, 0, null);
		return new double[] { totalW, p[0], p[1], p[2] };
	}
}
