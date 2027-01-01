package io.openems.edge.controller.ess.battery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

public class PhaseCapTest {

	@Test
	void sharesFromTheConfiguredPhases() {
		var third = 1.0 / 3;
		assertArrayEquals(new double[] { third, third, third }, ControllerEssBatteryImpl.sharesOf("L1L2L3"), 1e-9);
		assertArrayEquals(new double[] { 0, 1, 0 }, ControllerEssBatteryImpl.sharesOf("L2"), 1e-9);
		assertArrayEquals(new double[] { third, third, third }, ControllerEssBatteryImpl.sharesOf(""), 1e-9);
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
