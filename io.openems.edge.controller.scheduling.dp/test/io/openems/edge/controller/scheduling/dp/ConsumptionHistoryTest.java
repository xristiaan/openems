package io.openems.edge.controller.scheduling.dp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

public class ConsumptionHistoryTest {

	private static final Instant NOON = Instant.parse("2027-01-08T12:00:00Z");

	@Test
	void theSameQuarterOnThePreviousDays() {
		var h = new ConsumptionHistory(900);
		// a week ago and two days ago at noon: 900 W on L1 only, then 1500 W evenly
		h.put(NOON.minus(Duration.ofDays(7)), 900.0, 900.0, 0.0, 0.0);
		h.put(NOON.minus(Duration.ofDays(2)), 1500.0, 500.0, 500.0, 500.0);
		var f = h.forecast(NOON, 2, 7, 300);
		assertArrayEquals(new double[] { 1200, 700, 250, 250 }, f[0], 1e-9);
		// the next quarter has no history: the flat base load, evenly
		assertArrayEquals(new double[] { 300, 100, 100, 100 }, f[1], 1e-9);
	}

	@Test
	void olderDaysAreLeftOut() {
		var h = new ConsumptionHistory(900);
		h.put(NOON.minus(Duration.ofDays(8)), 900.0, 300.0, 300.0, 300.0);
		assertArrayEquals(new double[] { 300, 100, 100, 100 }, h.forecast(NOON, 1, 7, 300)[0], 1e-9);
	}

	@Test
	void withoutPhasesTheTotalIsSpreadEvenly() {
		var h = new ConsumptionHistory(900);
		h.put(NOON.minus(Duration.ofDays(1)), 600.0, null, 200.0, 400.0);
		assertArrayEquals(new double[] { 600, 200, 200, 200 }, h.forecast(NOON, 1, 7, 300)[0], 1e-9);
	}
}
