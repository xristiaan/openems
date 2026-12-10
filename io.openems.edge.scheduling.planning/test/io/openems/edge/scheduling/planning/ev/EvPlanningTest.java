package io.openems.edge.scheduling.planning.ev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.algorithm.TimeSlot;

public class EvPlanningTest {

	// 60 kWh, 3 x 16 A = 11 kW.
	private static final EvPhysicsConfig CAR = new EvPhysicsConfig(60_000, 3, 6, 16, 230, 0.9, 1.0, 0.9);
	private static final EvPlanning.Settings SETTINGS = new EvPlanning.Settings(CAR, 0.50, 0.5, 2, 0);

	private static List<TimeSlot> slots(double... buyPerSlot) {
		var out = new ArrayList<TimeSlot>();
		for (var price : buyPerSlot) {
			out.add(new TimeSlot(price, Double.MAX_VALUE));
		}
		return out;
	}

	private static double[] repeat(int n, double value) {
		var a = new double[n];
		java.util.Arrays.fill(a, value);
		return a;
	}

	private static double[] concat(double[] a, double[] b) {
		var out = java.util.Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}

	private static double energyKwh(EvPlanning.Result result, int from, int to) {
		var sum = 0.0;
		for (var i = from; i < to; i++) {
			sum += result.plan().slots().get(i).energyUsedWh() / 1000;
		}
		return sum;
	}

	@Test
	void physicsRespectsMinimumCurrentTaperAndChargeLimit() {
		var physics = new EvPhysics(CAR, Integer.MAX_VALUE);
		assertEquals(0, physics.commandedPowerW(EvMode.ON, 3_000), 1e-9, "below 3 x 6 A: no charging");
		assertEquals(3 * 230 * 7, physics.commandedPowerW(EvMode.ON, 5_000), 1e-9, "rounded down to whole A");
		assertEquals(CAR.maxPowerW() * 0.6, physics.maxPowerAtW(0.95), 1e-6, "halfway the taper");
		var nearlyFull = physics.apply(0.995, EvMode.BOOST, 0, 0, null);
		assertEquals(1.0, nearlyFull.nextState(), 1e-9);
		assertEquals(0.005 * 60_000 / 0.9, nearlyFull.energyUsedWh(), 1e-6);
		assertEquals(0, new EvPhysics(CAR, 3).apply(0.5, EvMode.BOOST, 3, 0, null).energyUsedWh(), 1e-9,
				"gone after the departure");
	}

	@Test
	void itChargesInTheCheapestSlotsBeforeTheDeparture() {
		// 40 slots: the first 20 expensive, the last 20 cheap; leave at slot 40
		// with 30 % more (18 kWh in the battery = 20 kWh from the grid: 8 slots).
		var prices = concat(repeat(20, 0.50), concat(repeat(20, 0.20), repeat(16, 0.50)));
		var result = EvPlanning.plan(slots(prices), SETTINGS, 0.40, new EvPlanning.Session(40, 0.70), EvMode.OFF,
				0);
		assertEquals(0, energyKwh(result, 0, 20), 1e-6, "nothing in the expensive slots");
		assertTrue(result.plan().slots().get(40).endState() >= 0.70 - 0.005, "target reached");
		assertEquals(0, energyKwh(result, 40, 56), 1e-9, "gone");
	}

	@Test
	void theDeadlineWinsOverAHighPrice() {
		// Leave at slot 8; 8 slots at full power are just enough for +30 %.
		// At 0.40 €/kWh (0.44 per stored kWh) charging beats the 0.50 €/kWh
		// Deadline Missed cost, even though cheaper energy comes later.
		var prices = concat(repeat(8, 0.40), repeat(8, 0.05));
		var result = EvPlanning.plan(slots(prices), SETTINGS, 0.40, new EvPlanning.Session(8, 0.70), EvMode.OFF,
				0);
		assertEquals(0.70, result.plan().slots().get(8).endState(), 1e-6, "charged to the target before leaving");
		assertTrue(result.slack().isPresent() && result.slack().getAsInt() <= 1, "no slack left");
		// Dearer than the Deadline Missed cost: then a shortfall is cheaper.
		var dear = EvPlanning.plan(slots(repeat(16, 0.90)), SETTINGS, 0.40, new EvPlanning.Session(8, 0.70),
				EvMode.OFF, 0);
		assertEquals(0.40, dear.plan().slots().get(8).endState(), 1e-9);
	}

	@Test
	void aSmallSessionStopsAtTheTarget() {
		// +4 % (2.4 kWh) is less than one slot at full power: ON stops there.
		var result = EvPlanning.plan(slots(repeat(32, 0.40)), SETTINGS, 0.30, new EvPlanning.Session(20, 0.34),
				EvMode.OFF, 0);
		assertEquals(0.34, result.plan().slots().get(20).endState(), 1e-6);
		assertEquals(0.04 * 60 / 0.9, energyKwh(result, 0, 20), 1e-6);
	}

	@Test
	void beyondTheTargetOnlyWhenEnergyIsCheap() {
		var normal = EvPlanning.plan(slots(repeat(32, 0.30)), SETTINGS, 0.80, new EvPlanning.Session(32, 0.80),
				EvMode.OFF, 0);
		assertEquals(0, energyKwh(normal, 0, 32), 1e-9, "at target and an ordinary price: idle");
		var prices = concat(repeat(8, 0.01), repeat(24, 0.30));
		var cheap = EvPlanning.plan(slots(prices), SETTINGS, 0.80, new EvPlanning.Session(32, 0.80), EvMode.OFF,
				0);
		assertTrue(energyKwh(cheap, 0, 8) > 5, "almost free energy is stored beyond the target");
	}

	@Test
	void aDepartureBeyondThePlanStillCountsTheEnergyNeeded() {
		// The plan sees 16 slots; the car leaves at slot 40. Cheap now, dearer
		// on average: charge now rather than later.
		var prices = concat(repeat(8, 0.10), repeat(8, 0.60));
		var result = EvPlanning.plan(slots(prices), SETTINGS, 0.30, new EvPlanning.Session(40, 0.70), EvMode.OFF,
				0);
		assertTrue(energyKwh(result, 0, 8) > 15, "charges in the cheap slots: " + energyKwh(result, 0, 8));
		assertEquals(0, energyKwh(result, 8, 16), 1e-6, "and leaves the rest for after the plan");
	}
}
