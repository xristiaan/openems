package io.openems.edge.scheduling.planning.heatpump;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.zone.ComfortZoneMode;
import io.openems.edge.scheduling.planning.zone.DeviceType;
import io.openems.edge.scheduling.planning.zone.Efficiency;
import io.openems.edge.scheduling.planning.zone.ZoneHeatConsumer;
import io.openems.edge.scheduling.planning.zone.ZoneModeSwitchingMatrix;
import io.openems.edge.scheduling.planning.zone.ZonePhysicsConfig;
import io.openems.edge.scheduling.planning.zone.ZonePlanning;

class HeatPumpPlanningTest {

	private static final int SLOTS = 96;

	private static HeatPumpConfig config(Hybrid hybrid) {
		return new HeatPumpConfig(Efficiency.parse("7/35=3.9, 2/35=3.4, -7/35=2.5", ""), HeatingCurve.parse("-10=40, 15=30"),
				55, 2, 6_000, 0.02, 1.0, -5, 5, 0.05, hybrid);
	}

	/** A house: 150 W/K, 40 h time constant, 20 °C from 07:00, 18 °C at night. */
	private static ZoneHeatConsumer house(double[] outdoorC, ZonePlanning.Result[] last) {
		var physics = new ZonePhysicsConfig(true, 6.0, 150, 8_000, 8_000, 12, 24, Efficiency.parse("", ""), outdoorC,
				450, 1, TimeSlot.DURATION_HOURS);
		var schedule = new double[SLOTS];
		for (var i = 0; i < SLOTS; i++) {
			var hour = i / 4;
			schedule[i] = hour >= 7 && hour < 22 ? 20 : 18;
		}
		var template = new ZonePlanning(physics, new ZoneModeSwitchingMatrix(DeviceType.MODULATING, 0, 1, 1), 1.5,
				new ZonePlanning.DeviationCost(0.10, 0.10, 0.05, 0.05), 0.5, null, schedule);
		return new ZoneHeatConsumer("house", physics, template, 19, ComfortZoneMode.ON, last);
	}

	/** Cheap until 06:00, dear 17-21, normal otherwise. */
	private static List<TimeSlot> slots() {
		var out = new ArrayList<TimeSlot>();
		for (var i = 0; i < SLOTS; i++) {
			var hour = i / 4;
			var price = hour < 6 ? 0.10 : hour >= 17 && hour < 21 ? 0.50 : 0.25;
			out.add(new TimeSlot(price, price - 0.05, 400, 0, Double.MAX_VALUE, 10_000));
		}
		return out;
	}

	private static double[] outdoor(double c) {
		var out = new double[SLOTS];
		java.util.Arrays.fill(out, c);
		return out;
	}

	@Test
	void theHeatPumpTurnsTheHousesHeatIntoElectricity() {
		var last = new ZonePlanning.Result[1];
		var result = HeatPumpPlanning.plan(slots(), config(null), outdoor(5), List.of(house(outdoor(5), last)),
				HeatPumpMode.NORMAL);
		var heat = result.children().get("house").heatW();
		var cop = config(null).cop(Circuit.SPACE_HEATING, 5, false);
		for (var i = 0; i < SLOTS; i++) {
			assertTrue(result.electricW()[i] >= 0);
			if (!result.children().get("house").boost()[i]) {
				assertEquals(heat[i] / cop, result.electricW()[i], 1e-6);
			}
			assertTrue(heat[i] <= config(null).maxHeatW(5) + 1e-6, "within the heat pump's output");
		}
		var heatKwh = java.util.Arrays.stream(heat).sum() / 4000;
		// 150 W/K from 5 °C plus 3 K of gains to about 19.4 °C: roughly 40 kWh.
		assertTrue(heatKwh > 30 && heatKwh < 50, "about H·ΔT·24h: " + heatKwh);
	}

	@Test
	void itHeatsLessInTheDearEveningThanInTheCheapNight() {
		var last = new ZonePlanning.Result[1];
		var result = HeatPumpPlanning.plan(slots(), config(null), outdoor(5), List.of(house(outdoor(5), last)),
				HeatPumpMode.NORMAL);
		var w = result.electricW();
		var night = 0.0;
		var evening = 0.0;
		for (var i = 0; i < SLOTS; i++) {
			var hour = i / 4;
			if (hour < 6) {
				night += w[i];
			} else if (hour >= 17 && hour < 21) {
				evening += w[i];
			}
		}
		assertTrue(night / 24 > evening / 16, "night " + night / 24 + " W vs evening " + evening / 16 + " W");
	}

	@Test
	void aHybridHeatsWithGasBelowTheSwitchTemperature() {
		var hybrid = new Hybrid(24_000, 0.9, 0.14, Hybrid.Control.CAPACITY, 0.0);
		var last = new ZonePlanning.Result[1];
		var result = HeatPumpPlanning.plan(slots(), config(hybrid), outdoor(-3), List.of(house(outdoor(-3), last)),
				HeatPumpMode.NORMAL);
		for (var i = 0; i < SLOTS; i++) {
			assertEquals(0, result.electricW()[i], 1e-9);
		}
		assertTrue(java.util.Arrays.stream(result.gasHeatW()).sum() > 0);
	}
}
