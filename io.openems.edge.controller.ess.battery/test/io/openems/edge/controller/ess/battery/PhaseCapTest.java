package io.openems.edge.controller.ess.battery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.planning.battery.BatteryPhysicsConfig;
import io.openems.edge.scheduling.planning.battery.PeakReserve;

public class PhaseCapTest {

	@Test
	void sharesFromTheConfiguredPhases() {
		var third = 1.0 / 3;
		assertArrayEquals(new double[] { third, third, third }, ControllerEssBatteryImpl.sharesOf("L1L2L3"), 1e-9);
		assertArrayEquals(new double[] { 0, 1, 0 }, ControllerEssBatteryImpl.sharesOf("L2"), 1e-9);
		assertArrayEquals(new double[] { third, third, third }, ControllerEssBatteryImpl.sharesOf(""), 1e-9);
	}

	// 10 kWh, normal band 10-90 %, 0.5C normal, 1C boost discharge, 100 % efficient.
	private static final BatteryPhysicsConfig BAT = new BatteryPhysicsConfig(10_000, 0.1, 0.9, 0.05, 0.95, 0.5, 0.5, 0.5,
			1.0, 0.5, 0.5, 0.5, 1.0, 1.0, 1.0, 0.03, 2.0, true, true);
	private static final PeakReserve RESERVE = new PeakReserve(2); // 2 kWh: the planning's bottom is 30 %

	@Test
	void thePlanningKeepsTheReserve() {
		assertEquals(0.3, RESERVE.planned(BAT).socMinNormal(), 1e-9);
		assertEquals(0.1, PeakReserve.NONE.planned(BAT).socMinNormal(), 1e-9);
	}

	@Test
	void aPhaseAboveItsFuseTakesFromTheReserve() {
		// at 25 % (in the reserve) the guard asks 4.5 kW: delivered at full power
		assertEquals(4500, ControllerEssBatteryImpl.withReserve(0, RESERVE, BAT, 0.25, 4500));
		// more than the boost C-rate (10 kW) is not possible
		assertEquals(10_000, ControllerEssBatteryImpl.withReserve(0, RESERVE, BAT, 0.25, 15_000));
		// at the original bottom nothing is left
		assertEquals(0, ControllerEssBatteryImpl.withReserve(0, RESERVE, BAT, 0.1, 4500));
		// already discharging more: unchanged
		assertEquals(6000, ControllerEssBatteryImpl.withReserve(6000, RESERVE, BAT, 0.5, 4500));
	}

	@Test
	void theReserveIsRefilledWhenThereIsRoom() {
		// at 25 %, 0.5 kWh missing: refilled within the quarter (2 kW), at most 0.5C = 5 kW
		assertEquals(-2000, ControllerEssBatteryImpl.withReserve(0, RESERVE, BAT, 0.25, 0));
		// full reserve: nothing; discharging for the house: left alone
		assertEquals(0, ControllerEssBatteryImpl.withReserve(0, RESERVE, BAT, 0.5, 0));
		assertEquals(800, ControllerEssBatteryImpl.withReserve(800, RESERVE, BAT, 0.25, 0));
		// no reserve configured: unchanged
		assertEquals(0, ControllerEssBatteryImpl.withReserve(0, PeakReserve.NONE, BAT, 0.25, 4500));
	}

	@Test
	void onlyChargingIsCapped() {
		// discharge-positive: -3000 is charging 3 kW
		assertEquals(-2000, ControllerEssBatteryImpl.capCharge(-3000, 2000));
		assertEquals(-1000, ControllerEssBatteryImpl.capCharge(-1000, 2000));
		assertEquals(2500, ControllerEssBatteryImpl.capCharge(2500, 0));
		assertEquals(0, ControllerEssBatteryImpl.capCharge(-3000, -50));
		assertEquals(-3000, ControllerEssBatteryImpl.capCharge(-3000, Double.MAX_VALUE));
	}
}
