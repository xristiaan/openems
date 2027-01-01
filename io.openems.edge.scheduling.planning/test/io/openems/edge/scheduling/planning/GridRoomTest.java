package io.openems.edge.scheduling.planning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class GridRoomTest {

	private static final double[] EVEN = { 1.0 / 3, 1.0 / 3, 1.0 / 3 };
	private static final double[] L1 = { 1, 0, 0 };

	@Test
	void withoutPhasesOnlyTheTotalCounts() {
		var room = new GridRoom(9000, 5000, null);
		assertFalse(room.perPhase());
		assertEquals(9000 - 2000 - 1000, room.importRoomW(2000, 1000, new double[] { 1, 0, 0 }, null), 1e-9);
		assertEquals(7000, room.exportRoomW(2000), 1e-9);
	}

	@Test
	void theTightestPhaseLimitsAThreePhaseResource() {
		// 3 kW a phase; 2.4 kW of load all on L1 leaves L1 0.6 kW, so an even
		// three-phase resource may draw 1.8 kW (0.6 kW on each phase).
		var room = new GridRoom(9000, 5000, new double[][] { EVEN });
		assertTrue(room.perPhase());
		assertEquals(1800, room.importRoomW(2400, 0, new double[] { 1, 0, 0 }, null), 1e-9);
		// the same load spread evenly: only the total limits
		assertEquals(6600, room.importRoomW(2400, 0, null, null), 1e-9);
	}

	@Test
	void aPeakGoesOnItsOwnPhase() {
		var room = new GridRoom(9000, 5000, new double[][] { EVEN });
		// 600 W evenly, a 2 kW sauna peak on L2: L2 carries 2.2 kW, 0.8 kW left
		var load = GridRoom.phaseLoad(600, null, 2000, new double[] { 0, 1, 0 });
		assertEquals(200, load[0], 1e-9);
		assertEquals(2200, load[1], 1e-9);
		assertEquals(2400, room.importRoomW(600, 2000, null, new double[] { 0, 1, 0 }), 1e-9);
	}

	@Test
	void theGuardCapsTheNextResourceByWhatTheOthersDraw() {
		var room = new GridRoom(9000, 5000, new double[][] { EVEN, L1 });
		var guard = new PhaseGuard(room, new double[] { 1000, 500, 500 });
		assertTrue(guard.active());
		// a single-phase resource on L1: 2 kW left there
		assertEquals(2000, guard.maxFor(L1), 1e-9);
		// a car on three phases draws 3 kW; then L1 has 1 kW left
		guard.add(3000, EVEN);
		assertEquals(1000, guard.maxFor(L1), 1e-9);
		// production on L1 makes room
		guard.add(-600, L1);
		assertEquals(1600, guard.maxFor(L1), 1e-9);
	}

	@Test
	void theGuardIsOffWithoutPhases() {
		var guard = new PhaseGuard(new GridRoom(9000, 5000, null), new double[] { 5000, 0, 0 });
		assertFalse(guard.active());
		assertEquals(Double.MAX_VALUE, guard.maxFor(L1), 0);
	}
}
