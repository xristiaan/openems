package io.openems.edge.controller.ev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.planning.ev.EvMode;
import io.openems.edge.scheduling.planning.ev.EvPhysicsConfig;

public class EvExecutionTest {

	// three phases, 6-16 A: 690 W an ampere
	private static final EvPhysicsConfig CAR = new EvPhysicsConfig(60_000, 3, 6, 16, 230, 0.9, 1.0, 0.9);
	private static final Instant T = Instant.parse("2027-01-08T18:00:00Z");
	private static final double NONE = Double.MAX_VALUE;

	@Test
	void aFastChargerFollowsTheCap() {
		var e = new EvExecution(CAR, Duration.ofMinutes(5));
		assertEquals(new EvExecution.Command(true, 16, false), e.next(T, 900, EvMode.BOOST, 0, NONE, false));
		assertEquals(new EvExecution.Command(true, 10, false), e.next(T.plusSeconds(1), 900, EvMode.BOOST, 0, 7000, false));
		// no room: a pause, the current kept
		var c = e.next(T.plusSeconds(2), 900, EvMode.BOOST, 0, 2000, false);
		assertFalse(c.charging());
		assertTrue(c.paused());
		assertEquals(10, c.currentA());
	}

	@Test
	void aSlowChargerKeepsTheSlotsCurrentAndPausesWithin() {
		var e = new EvExecution(CAR, Duration.ofMinutes(5));
		assertEquals(new EvExecution.Command(true, 12, false), e.next(T, 900, EvMode.FORCED, 0, 12 * 690, true));
		// more room within the slot: the current stays
		assertEquals(new EvExecution.Command(true, 12, false), e.next(T.plusSeconds(60), 900, EvMode.FORCED, 0, NONE, true));
		// less room within the slot: a pause, not a current change
		assertEquals(new EvExecution.Command(false, 12, true), e.next(T.plusSeconds(120), 900, EvMode.FORCED, 0, 8 * 690, true));
		// the next slot: the lower current
		assertEquals(new EvExecution.Command(true, 8, false), e.next(T.plusSeconds(900), 900, EvMode.FORCED, 0, 8 * 690, true));
	}

	@Test
	void offIsNotAPauseByTheGuard() {
		var e = new EvExecution(CAR, Duration.ofMinutes(5));
		var c = e.next(T, 900, EvMode.OFF, 0, NONE, false);
		assertFalse(c.charging());
		assertFalse(c.paused());
	}

	@Test
	void theSessionAndItsSoc() {
		var zone = ZoneId.of("Europe/Amsterdam");
		// 19:00 local: tomorrow 07:30
		var plugIn = Instant.parse("2027-01-08T18:00:00Z");
		assertEquals(Instant.parse("2027-01-09T06:30:00Z"),
				EvSessionTracker.nextDeparture(plugIn, LocalTime.of(7, 30), zone));
		var s = new EvSessionTracker();
		s.update(plugIn, true, LocalTime.of(7, 30), zone);
		assertTrue(s.active());
		assertEquals(50, s.departureSlot(plugIn, 900)); // 12.5 hours
		s.update(plugIn.plusSeconds(60), false, LocalTime.of(7, 30), zone);
		assertFalse(s.active());
		// 10 kWh into 60 kWh at 90 %: 30 % + 15 %
		assertEquals(0.45, EvSessionTracker.soc(null, 10_000L, 0.3, 60_000, 0.9, 1.0), 1e-9);
		assertEquals(0.62, EvSessionTracker.soc(62, 10_000L, 0.3, 60_000, 0.9, 1.0), 1e-9);
	}
}
