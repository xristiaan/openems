package io.openems.edge.scheduling.planning.advice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice.Advice;
import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice.BlockMode;

public class SwitchOnAdviceTest {

	private static final Instant T = Instant.parse("2027-01-08T18:00:00Z");
	private static final double[] THREE = { 1.0 / 3, 1.0 / 3, 1.0 / 3 };
	// 3 x 25 A
	private static final double PHASE_W = 25 * 230;

	// a 9 kW sauna: 13.0 A per phase
	private static SwitchOnAdvice sauna(BlockMode mode) {
		return new SwitchOnAdvice(SwitchOnAdvice.loadCurrentA(9000, "L1L2L3"), Duration.ofSeconds(60), mode,
				Duration.ofSeconds(30), Duration.ofMinutes(5), true);
	}

	private static PhaseRoom room(double l1A, double l2A, double l3A, double carW, double batterySupportW) {
		return PhaseRoom.of(PHASE_W, new double[] { l1A * 230, l2A * 230, l3A * 230 },
				List.of(new PhaseRoom.Resource(THREE, carW, 0), new PhaseRoom.Resource(THREE, 0, batterySupportW)));
	}

	@Test
	void theRoomPerPhase() {
		// 20 A on L1 with the car at 6.9 kW (10 A a phase), battery reserve 6.9 kW
		var r = room(20, 12, 12, 6900, 6900);
		assertEquals(5, r.nowA()[0], 1e-9);
		assertEquals(15, r.steeredA()[0], 1e-9);
		assertEquals(10, r.batteryA()[0], 1e-9);
		assertNull(PhaseRoom.of(PHASE_W, null, List.of()));
	}

	@Test
	void greenOrangeRed() {
		// the car makes room: L1 5 A free + 10 A from the car = 15 >= 13 A
		assertEquals(Advice.GREEN, sauna(BlockMode.ADVISE).update(T, room(20, 12, 12, 6900, 0), false));
		// without the car only with the battery: 5 + 10 >= 13
		assertEquals(Advice.ORANGE, sauna(BlockMode.ADVISE).update(T, room(20, 12, 12, 0, 6900), false));
		// the oven on L1: no room
		var s = sauna(BlockMode.ADVISE);
		assertEquals(Advice.RED, s.update(T, room(22, 12, 12, 0, 0), false));
		assertEquals(0, s.fullestPhase());
		assertEquals(Advice.UNKNOWN, s.update(T, null, false));
	}

	@Test
	void aColourChangesOnlyAfterTheDelayAndLeavingRedNeedsAMargin() {
		var s = sauna(BlockMode.ADVISE);
		assertEquals(Advice.RED, s.update(T, room(13, 12, 12, 0, 0), false)); // 12 A free
		// 13 A free: fits exactly, but leaving red needs 13 + 1.3
		assertEquals(Advice.RED, s.update(T.plusSeconds(90), room(12, 12, 12, 0, 0), false));
		assertEquals(Advice.RED, s.update(T.plusSeconds(100), room(10, 10, 10, 0, 0), false)); // 15 A: starts the delay
		assertEquals(Advice.RED, s.update(T.plusSeconds(150), room(10, 10, 10, 0, 0), false));
		assertEquals(Advice.GREEN, s.update(T.plusSeconds(160), room(10, 10, 10, 0, 0), false));
	}

	@Test
	void whileItRunsItsOwnCurrentDoesNotCount() {
		var s = sauna(BlockMode.ADVISE);
		// 24 A on each phase with the sauna in it: 1 A free, still green
		assertEquals(Advice.GREEN, s.update(T, room(24, 24, 24, 0, 0), true));
	}

	@Test
	void blockStartOnlyNeverCutsASession() {
		var s = sauna(BlockMode.START_ONLY);
		s.update(T, room(22, 12, 12, 0, 0), false);
		assertFalse(s.allow(false)); // red: may not start
		s.update(T, room(30, 30, 30, 0, 0), true);
		assertTrue(s.allow(true)); // running: never cut
	}

	@Test
	void alsoShedCutsAfterAPersistentOverloadAndResumesOnGreen() {
		var s = sauna(BlockMode.ALSO_SHED);
		s.update(T, room(20, 20, 20, 0, 0), true);
		assertTrue(s.allow(true));
		s.update(T.plusSeconds(1), room(27, 20, 20, 0, 0), true); // L1 above the fuse
		assertTrue(s.allow(true));
		s.update(T.plusSeconds(31), room(27, 20, 20, 0, 0), true);
		assertTrue(s.shed());
		assertFalse(s.allow(true));
		// the sauna is off now, the oven too: green after the delay, then 5 minutes
		s.update(T.plusSeconds(40), room(5, 5, 5, 0, 0), false);
		s.update(T.plusSeconds(101), room(5, 5, 5, 0, 0), false);
		assertFalse(s.allow(false));
		s.update(T.plusSeconds(101 + 300), room(5, 5, 5, 0, 0), false);
		assertTrue(s.allow(false));
	}

	@Test
	void theLoadsCurrent() {
		assertArrayEquals(new double[] { 0, 3000 / 230.0, 0 }, SwitchOnAdvice.loadCurrentA(3000, "L2"), 1e-9);
	}
}
