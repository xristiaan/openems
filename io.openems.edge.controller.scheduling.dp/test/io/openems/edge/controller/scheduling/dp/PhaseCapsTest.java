package io.openems.edge.controller.scheduling.dp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.planning.GridRoom;

public class PhaseCapsTest {

	private static final double[] EVEN = { 1.0 / 3, 1.0 / 3, 1.0 / 3 };
	private static final double[] L1 = { 1, 0, 0 };

	@Test
	void theBatteryGetsTheRoomOfItsTightestPhase() {
		// 3x13 A ~ 9 kW, 3 kW a phase. The meter shows 2.5 kW on L1 while the
		// battery charges 1.5 kW evenly (0.5 kW a phase): without it L1 carries
		// 2 kW, so 1 kW is left there and the battery may charge 3 kW.
		var room = new GridRoom(9000, 9000, new double[][] { EVEN });
		var caps = PhaseCaps.compute(room, new double[] { 2500, 1000, 1000 },
				List.of(new PhaseCaps.Entry(EVEN, 1500, true)));
		assertEquals(3000, caps[0], 1e-9);
	}

	@Test
	void theBatteryComesLast() {
		// A single-phase resource on L1 drawing 1 kW and the battery on three
		// phases; without them L1 carries 1.5 kW. The first may take the 1.5 kW
		// left on L1; counting its 1 kW, 0.5 kW is left on L1 for the battery,
		// which may then charge 1.5 kW (0.5 kW a phase).
		var room = new GridRoom(9000, 9000, new double[][] { EVEN, L1 });
		var caps = PhaseCaps.compute(room, new double[] { 2500, 500, 500 }, List.of(//
				new PhaseCaps.Entry(EVEN, 0, true), //
				new PhaseCaps.Entry(L1, 1000, false)));
		assertEquals(1500, caps[1], 1e-9);
		assertEquals(1500, caps[0], 1e-9);
	}

	@Test
	void aPhaseAboveItsFuseAsksTheBatteryToDischarge() {
		// L1 carries 4 kW (1 kW above its 3 kW) while the battery idles: it must deliver 3 x 1 kW.
		var room = new GridRoom(9000, 9000, new double[][] { EVEN });
		var r = PhaseCaps.computeAll(room, new double[] { 4000, 1000, 1000 },
				List.of(new PhaseCaps.Entry(EVEN, 0, true)));
		assertEquals(0, r.caps()[0], 1e-9);
		assertEquals(3000, r.demands()[0], 1e-9);
		// already discharging 1.5 kW (the meter shows 3.5 kW on L1): still 3 kW in all
		r = PhaseCaps.computeAll(room, new double[] { 3500, 500, 500 }, List.of(new PhaseCaps.Entry(EVEN, -1500, true)));
		assertEquals(3000, r.demands()[0], 1e-9);
	}

	@Test
	void noCapWithoutAMeterPerPhase() {
		var room = new GridRoom(9000, 9000, new double[][] { EVEN });
		var caps = PhaseCaps.compute(room, null, List.of(new PhaseCaps.Entry(EVEN, 1000, true)));
		assertEquals(Double.MAX_VALUE, caps[0], 0);
	}
}
