package io.openems.edge.controller.scheduling.dp;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import io.openems.edge.scheduling.planning.LoadForecast;

/**
 * The site's measured consumption per slot (the total and L1, L2, L3), from
 * the Pi's history, and the base load forecast made from it the same way as
 * the simulator's ({@link LoadForecast}, 2027-01-01): per slot the average of
 * the same slot on the previous days, falling back to the flat base load
 * spread evenly.
 */
final class ConsumptionHistory {

	private final long slotSeconds;
	private final Map<Long, double[]> bySlot = new HashMap<>();

	ConsumptionHistory(long slotSeconds) {
		this.slotSeconds = slotSeconds;
	}

	/**
	 * Adds a measured slot.
	 *
	 * @param start  the slot's start
	 * @param totalW the total consumption, in W, or null when unknown
	 * @param l1W    L1's, or null
	 * @param l2W    L2's, or null
	 * @param l3W    L3's, or null
	 */
	void put(Instant start, Double totalW, Double l1W, Double l2W, Double l3W) {
		if (totalW == null) {
			return;
		}
		var phases = l1W == null || l2W == null || l3W == null ? null : new double[] { l1W, l2W, l3W };
		this.bySlot.put(this.key(start), LoadForecast.vector(totalW, phases));
	}

	/**
	 * The forecast per slot from {@code start}.
	 *
	 * @param start     the first slot's start
	 * @param slotCount the number of slots
	 * @param days      the previous days averaged
	 * @param flatW     the fallback base load, in W
	 * @return per slot {@code [total, l1, l2, l3]}
	 */
	double[][] forecast(Instant start, int slotCount, int days, double flatW) {
		var out = new double[slotCount][];
		var perDay = 86_400 / this.slotSeconds;
		var first = this.key(start);
		for (var h = 0; h < slotCount; h++) {
			final var slot = first + h;
			var avg = LoadForecast.previousDays(d -> this.bySlot.get(slot - d * perDay), days);
			out[h] = avg != null ? avg : LoadForecast.vector(flatW, null);
		}
		return out;
	}

	int size() {
		return this.bySlot.size();
	}

	private long key(Instant t) {
		return Math.floorDiv(t.getEpochSecond(), this.slotSeconds);
	}
}
