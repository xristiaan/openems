package io.openems.edge.scheduling.planning.ev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

public class EvCurrentTest {

	// three phases, 6-16 A: 690 W an ampere
	private static final EvPhysicsConfig CAR = new EvPhysicsConfig(60_000, 3, 6, 16, 230, 0.9, 1.0, 0.9);
	private static final double NONE = Double.MAX_VALUE;

	@Test
	void theModesCurrent() {
		assertEquals(0, EvCurrent.currentA(CAR, EvMode.OFF, 5000, NONE));
		assertEquals(7, EvCurrent.currentA(CAR, EvMode.ON, 5000, NONE)); // 7.2 A rounded down
		assertEquals(0, EvCurrent.currentA(CAR, EvMode.ON, 3000, NONE)); // 4.3 A: below the minimum
		assertEquals(16, EvCurrent.currentA(CAR, EvMode.BOOST, 0, NONE));
		assertEquals(16, EvCurrent.currentA(CAR, EvMode.FORCED, 0, NONE));
	}

	@Test
	void theGuardsCapInEveryMode() {
		// 6 kW of room: 8.7 A -> 8 A, also when forced
		assertEquals(8, EvCurrent.currentA(CAR, EvMode.FORCED, 0, 6000));
		assertEquals(8, EvCurrent.currentA(CAR, EvMode.BOOST, 0, 6000));
		assertEquals(7, EvCurrent.currentA(CAR, EvMode.ON, 5000, 6000));
		// below the minimum: a pause
		assertEquals(0, EvCurrent.currentA(CAR, EvMode.FORCED, 0, 3000));
	}

	@Test
	void theSimulatorsPhysicsKeepsToTheCap() {
		var physics = new EvPhysics(CAR, Integer.MAX_VALUE, 900);
		assertEquals(8 * 690.0, physics.commandedPowerW(EvMode.FORCED, 0, 6000), 1e-9);
		var r = physics.apply(0.2, EvMode.FORCED, 0, 0, 0.8, 6000);
		assertEquals(8 * 690.0 * 0.25, r.energyUsedWh(), 1e-6);
	}

	@Test
	void afterAPauseItWaitsForRoom() {
		var resume = new EvCurrent.Resume(Duration.ofMinutes(5));
		var t = Instant.parse("2027-01-08T18:00:00Z");
		assertEquals(10, resume.apply(t, 16, 10));
		assertEquals(0, resume.apply(t.plusSeconds(60), 16, 0)); // no room: paused
		assertTrue(resume.paused());
		assertEquals(0, resume.apply(t.plusSeconds(120), 16, 8)); // room again, but not for 5 minutes
		assertEquals(0, resume.apply(t.plusSeconds(300), 16, 8));
		assertEquals(0, resume.apply(t.plusSeconds(330), 16, 0)); // gone again: the wait starts over
		assertEquals(0, resume.apply(t.plusSeconds(400), 16, 8));
		assertEquals(8, resume.apply(t.plusSeconds(700), 16, 8)); // 5 minutes of room
		assertFalse(resume.paused());
		assertEquals(0, resume.apply(t.plusSeconds(800), 0, 8)); // the mode is OFF
	}
}
