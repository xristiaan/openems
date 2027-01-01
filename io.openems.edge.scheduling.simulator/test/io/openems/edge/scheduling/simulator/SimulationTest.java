package io.openems.edge.scheduling.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

class SimulationTest {

	/**
	 * Two winter-ish days in Amsterdam time: 400 W load with an evening peak,
	 * PV around noon, cheap nights and expensive evenings.
	 */
	private static JsonObject withCar(JsonObject json, boolean controlled) {
		// Plugged in at 18:00 local with 30 %, leaving at 07:00 with 80 %.
		var ev = new JsonObject();
		ev.addProperty("capacityWh", 60000);
		ev.addProperty("controlled", controlled);
		var sessions = new JsonArray();
		var session = new JsonObject();
		session.addProperty("arrive", "2026-06-02T16:00:00Z");
		session.addProperty("depart", "2026-06-03T05:00:00Z");
		session.addProperty("socAtArrival", 0.3);
		session.addProperty("targetSoc", 0.8);
		sessions.add(session);
		ev.add("sessions", sessions);
		json.add("ev", ev);
		return json;
	}

	@Test
	void theCarChargesInTheCheapNightAndReachesItsTarget() throws Exception {
		var sc = Scenario.parse(withCar(scenario(false, "perfect"), true));
		var simulation = new Simulation(sc);
		var quarters = simulation.run();
		for (var q : quarters) {
			assertEquals(q.loadW() - q.pvW() + q.evW() + q.batteryW(), q.gridW(), 1e-6);
			var hour = q.start().atZone(sc.zone()).getHour();
			if (hour >= 17 && hour < 21) {
				assertEquals(0, q.evW(), 1e-9, "not in the expensive evening " + q.start());
			}
		}
		var totals = simulation.evTotals();
		assertTrue(totals.shortfallKwh() < 0.7, "target reached: " + totals);
		assertTrue(totals.refChargedKwh() > 30, "the uncontrolled reference charges too: " + totals);
		var summary = Report.summary(sc, quarters, totals);
		assertTrue(summary.get("savingVsNoBatteryEur").getAsDouble() > 1, summary.toString());
	}

	@Test
	void anUncontrolledCarIsTheReference() throws Exception {
		var sc = Scenario.parse(withCar(scenario(false, "perfect"), false));
		var simulation = new Simulation(sc);
		var summary = Report.summary(sc, simulation.run(), simulation.evTotals());
		assertEquals(0, summary.get("savingVsNoBatteryEur").getAsDouble(), 1e-9);
	}

	@Test
	void planningOnceADayExecutesItsPlanAndSaves() throws Exception {
		// Two days are too short to compare the amounts (what is left in the
		// battery at the end isn't counted); that is measured on a year.
		var every = scenario(true, "perfect");
		every.add("planning", perfectLoad(false));
		var everySc = Scenario.parse(every);
		var savingEvery = Report.summary(everySc, new Simulation(everySc).run(), null)
				.get("savingVsNoBatteryEur").getAsDouble();
		var json = scenario(true, "perfect");
		json.add("planning", perfectLoad(true));
		var sc = Scenario.parse(json);
		var quarters = new Simulation(sc).run();
		for (var q : quarters) {
			assertEquals(q.loadW() - q.pvW() + q.batteryW(), q.gridW(), 1e-6);
		}
		var savingDaily = Report.summary(sc, quarters, null).get("savingVsNoBatteryEur").getAsDouble();
		assertTrue(savingDaily > 0.5 * savingEvery, "daily " + savingDaily + " vs every quarter " + savingEvery);
		assertTrue(quarters.stream().anyMatch(q -> "GRID_DISCHARGE".equals(q.batteryMode())),
				"executes the plan's grid trading between the daily plans");
	}

	@Test
	void hourSlotsGiveAboutTheSameResultAsQuarters() throws Exception {
		var quarterSc = Scenario.parse(scenario(true, "perfect"));
		var quarterSummary = Report.summary(quarterSc, new Simulation(quarterSc).run(), null);
		// The same days in hour slots: every fourth quarter.
		var json = scenario(true, "perfect");
		var quarters = json.getAsJsonArray("slots");
		var hours = new JsonArray();
		for (var i = 0; i < quarters.size(); i += 4) {
			hours.add(quarters.get(i));
		}
		json.add("slots", hours);
		var planning = new JsonObject();
		planning.addProperty("horizonSlots", 24);
		json.add("planning", planning);
		var sc = Scenario.parse(json);
		assertEquals(1.0, sc.slotHours(), 1e-9);
		var result = new Simulation(sc).run();
		for (var q : result) {
			assertEquals(q.loadW() - q.pvW() + q.batteryW(), q.gridW(), 1e-6);
		}
		var hourSummary = Report.summary(sc, result, null);
		var loadQuarter = quarterSummary.get("loadKwh").getAsDouble();
		var loadHour = hourSummary.get("loadKwh").getAsDouble();
		assertEquals(loadQuarter, loadHour, 0.05 * loadQuarter);
		assertTrue(hourSummary.get("savingVsNoBatteryEur").getAsDouble() > 0, hourSummary.toString());
	}

	private static JsonObject withHeatPump(JsonObject json, boolean controlled, Double switchTemperatureC) {
		var hp = new JsonObject();
		hp.addProperty("controlled", controlled);
		hp.addProperty("copPoints", "7/35=3.9, 2/35=3.4, -7/35=2.5");
		hp.addProperty("heatingCurve", "-10=40, 15=30");
		hp.addProperty("maxHeatW", 6000);
		var hybrid = new JsonObject();
		hybrid.addProperty("gasEurPerM3", 1.40);
		if (switchTemperatureC != null) {
			hybrid.addProperty("switchTemperatureC", switchTemperatureC);
		}
		hp.add("hybrid", hybrid);
		var zone = new JsonObject();
		zone.addProperty("id", "house");
		zone.addProperty("heatLossWPerK", 150);
		zone.addProperty("capacityKwhPerK", 6);
		zone.addProperty("gainsW", 450);
		var zones = new JsonArray();
		zones.add(zone);
		hp.add("zones", zones);
		json.add("heatPump", hp);
		for (var e : json.getAsJsonArray("slots")) {
			e.getAsJsonObject().addProperty("outdoorC", 3.0);
		}
		return json;
	}

	@Test
	void theHeatPumpShiftsHeatToCheapHoursWithoutLosingComfort() throws Exception {
		var sc = Scenario.parse(withHeatPump(scenario(false, "perfect"), true, null));
		var simulation = new Simulation(sc);
		var quarters = simulation.run();
		for (var q : quarters) {
			assertEquals(q.loadW() - q.pvW() + q.heatPumpW() + q.batteryW(), q.gridW(), 1e-6);
			assertTrue(q.roomC() > 15, "room " + q.roomC() + " at " + q.start());
		}
		var summary = Report.summary(sc, quarters, null, simulation.heatPumpTotals());
		var hp = summary.getAsJsonObject("heatPump");
		assertTrue(hp.get("electricKwh").getAsDouble() > 10, hp.toString());
		assertTrue(summary.get("savingVsNoBatteryEur").getAsDouble() > 0, summary.toString());
		assertTrue(hp.get("comfortDeficitKh").getAsDouble() < hp.get("thermostatComfortDeficitKh").getAsDouble() + 3,
				hp.toString());
	}

	/** The heat pump with a pool zone after the house (priority 1), sun on its water when ghi given. */
	private static Scenario withPool(Double ghiWm2) {
		var json = withHeatPump(scenario(false, "perfect"), true, null);
		var pool = new JsonObject();
		pool.addProperty("id", "pool");
		pool.addProperty("heatLossWPerK", 400);
		pool.addProperty("capacityKwhPerK", 56);
		pool.addProperty("emitterW", 10000);
		pool.addProperty("minC", 5);
		pool.addProperty("maxC", 30);
		pool.addProperty("initialC", 26);
		pool.addProperty("solarAreaM2", 25);
		pool.addProperty("priority", 1);
		pool.addProperty("countsComfort", false);
		var schedule = new JsonObject();
		schedule.addProperty("dayC", 27);
		schedule.addProperty("nightC", 27);
		pool.add("schedule", schedule);
		json.getAsJsonObject("heatPump").getAsJsonArray("zones").add(pool);
		json.getAsJsonObject("heatPump").addProperty("maxHeatW", 20000);
		for (var e : json.getAsJsonArray("slots")) {
			e.getAsJsonObject().addProperty("outdoorC", 18.0);
			if (ghiWm2 != null) {
				e.getAsJsonObject().addProperty("ghiWm2", ghiWm2);
			}
		}
		return Scenario.parse(json);
	}

	@Test
	void freeHeatIntoAPoolSavesHeatPumpElectricity() throws Exception {
		var kwh = new double[2];
		for (var i = 0; i < 2; i++) {
			var sc = withPool(null);
			// The same scenario with 3 kW of collector heat into the pool every slot.
			if (i == 1) {
				var slots = new java.util.ArrayList<Scenario.Slot>();
				for (var s : sc.slots()) {
					slots.add(new Scenario.Slot(s.start(), s.loadW(), s.pvW(), s.spotEurPerKwh(), s.pvForecastW(),
							s.outdoorC(), s.outdoorForecastC(), s.ghiWm2(), s.loadPeakW(), java.util.Map.of("pool", 3000.0), null, null));
				}
				sc = new Scenario(sc.name(), sc.zone(), sc.grid(), sc.tariff(), sc.planning(), sc.battery(), sc.pv(), sc.ev(),
						sc.heatPump(), slots);
			}
			var simulation = new Simulation(sc);
			var summary = Report.summary(sc, simulation.run(), null, simulation.heatPumpTotals());
			kwh[i] = summary.getAsJsonObject("heatPump").get("electricKwh").getAsDouble();
		}
		assertTrue(kwh[1] < 0.5 * kwh[0], "3 kW of free heat covers most of the 400 W/K x 9 K loss: " + kwh[1] + " vs " + kwh[0]);
	}

	@Test
	void theSunOnAPoolSavesHeatPumpElectricity() throws Exception {
		var kwh = new double[2];
		var i = 0;
		for (var ghi : new Double[] { null, 400.0 }) {
			var sc = withPool(ghi);
			var simulation = new Simulation(sc);
			var summary = Report.summary(sc, simulation.run(), null, simulation.heatPumpTotals());
			kwh[i++] = summary.getAsJsonObject("heatPump").get("electricKwh").getAsDouble();
		}
		assertTrue(kwh[0] > 1, "the pool needs heat without sun: " + kwh[0]);
		assertTrue(kwh[1] < 0.5 * kwh[0], "sun 400 W/m2 x 25 m2 covers most of the 400 W/K x 9 K loss: " + kwh[1] + " vs " + kwh[0]);
	}

	@Test
	void aZoneWithASeasonHeatsOnlyInItsMonths() {
		var summer = new Scenario.Schedule(27, 27, 0, 24 * 60, false, 5, 5, 9);
		var winter = new Scenario.Schedule(20, 18, 7 * 60, 22 * 60, false, 12, 10, 3);
		var zone = java.time.ZoneId.of("Europe/Amsterdam");
		assertEquals(27, summer.targetC(Instant.parse("2027-07-01T12:00:00Z"), zone), 1e-9);
		assertEquals(5, summer.targetC(Instant.parse("2027-01-15T12:00:00Z"), zone), 1e-9);
		assertEquals(20, winter.targetC(Instant.parse("2027-01-15T12:00:00Z"), zone), 1e-9);
		assertEquals(12, winter.targetC(Instant.parse("2027-07-01T12:00:00Z"), zone), 1e-9);
	}

	@Test
	void aHybridBelowItsSwitchTemperatureHeatsWithGas() throws Exception {
		var sc = Scenario.parse(withHeatPump(scenario(false, "perfect"), true, 5.0));
		var simulation = new Simulation(sc);
		var quarters = simulation.run();
		for (var q : quarters) {
			assertEquals(0, q.heatPumpW(), 1e-9);
		}
		var summary = Report.summary(sc, quarters, null, simulation.heatPumpTotals());
		assertTrue(summary.getAsJsonObject("ems").get("gasEur").getAsDouble() > 1, summary.toString());
	}

	private static JsonObject perfectLoad(boolean daily) {
		var planning = new JsonObject();
		planning.addProperty("loadForecast", "perfect");
		if (daily) {
			planning.addProperty("replan", "daily");
		}
		return planning;
	}

	@Test
	void planningOnceADayStillChargesTheCar() throws Exception {
		var json = withCar(scenario(false, "perfect"), true);
		var planning = new JsonObject();
		planning.addProperty("replan", "daily");
		json.add("planning", planning);
		var simulation = new Simulation(Scenario.parse(json));
		simulation.run();
		assertTrue(simulation.evTotals().shortfallKwh() < 0.7, "target reached: " + simulation.evTotals());
	}

	private static JsonObject scenario(boolean withBattery, String knowledge) {
		var json = new JsonObject();
		json.addProperty("name", "test");
		var tariff = new JsonObject();
		tariff.addProperty("priceKnowledge", knowledge);
		var buy = new JsonObject();
		buy.addProperty("taxEurPerKwh", 0.10);
		buy.addProperty("vatPercent", 21);
		tariff.add("buy", buy);
		json.add("tariff", tariff);
		var pv = new JsonObject();
		pv.addProperty("inverterRatedW", 5000);
		json.add("pv", pv);
		if (withBattery) {
			var battery = new JsonObject();
			battery.addProperty("capacityWh", 10000);
			battery.addProperty("initialSoc", 0.3);
			json.add("battery", battery);
		}
		var slots = new JsonArray();
		var start = Instant.parse("2026-06-01T22:00:00Z"); // 00:00 local
		for (var i = 0; i < 2 * 96; i++) {
			var hour = (i % 96) / 4.0;
			var s = new JsonObject();
			s.addProperty("start", start.plusSeconds(900L * i).toString());
			s.addProperty("loadW", hour >= 17 && hour < 21 ? 1500 : 400);
			s.addProperty("pvW", Math.max(0, 4000 * Math.sin(Math.PI * (hour - 6) / 14)));
			s.addProperty("spotEurPerKwh", hour < 6 ? 0.05 : hour >= 17 && hour < 21 ? 0.30 : 0.12);
			slots.add(s);
		}
		json.add("slots", slots);
		return json;
	}

	@Test
	void energyBalancesEveryQuarter() throws Exception {
		var sc = Scenario.parse(scenario(true, "perfect"));
		for (var q : new Simulation(sc).run()) {
			assertEquals(q.loadW() - q.pvW() + q.batteryW(), q.gridW(), 1e-6);
			assertTrue(q.soc() >= 0.05 - 1e-9 && q.soc() <= 0.95 + 1e-9, "SoC " + q.soc());
		}
	}

	@Test
	void theBatteryLowersTheCost() throws Exception {
		var sc = Scenario.parse(scenario(true, "perfect"));
		var summary = Report.summary(sc, new Simulation(sc).run());
		assertTrue(summary.get("savingVsNoBatteryEur").getAsDouble() > 0, summary.toString());
		assertTrue(summary.getAsJsonObject("ems").get("importKwh").getAsDouble() < summary
				.getAsJsonObject("referenceNoBattery").get("importKwh").getAsDouble(), summary.toString());
	}

	/** The scenario with a 5 kW peak within every night hour (a sauna heating up) and a connection limit. */
	private static Scenario withNightPeak(double limitW) {
		var json = scenario(true, "perfect");
		var grid = new JsonObject();
		grid.addProperty("importCapacityW", limitW);
		json.add("grid", grid);
		for (var e : json.getAsJsonArray("slots")) {
			var s = e.getAsJsonObject();
			var hour = Instant.parse(s.get("start").getAsString()).plusSeconds(7200).toString().substring(11, 13);
			if (Integer.parseInt(hour) < 6) {
				s.addProperty("loadPeakW", s.get("loadW").getAsDouble() + 5000);
			}
		}
		return Scenario.parse(json);
	}

	/** Quarters in which the battery pushes L1 over its fuse while the rest alone stays below it. */
	private static int batteryOverL1(Scenario sc, double phaseCapW) throws Exception {
		var n = 0;
		for (var q : new Simulation(sc).run()) {
			var rest = q.loadW() + q.peakExtraW() - q.pvW() / 3;
			if (rest <= phaseCapW && rest + q.batteryW() / 3 > phaseCapW + 1) {
				n++;
			}
		}
		return n;
	}

	@Test
	void theBatteryKeepsEveryPhaseBelowTheFuse() throws Exception {
		// 4.5 kW is 1.5 kW a phase; the whole house on L1 (1 kW more than usual, so that charging
		// at night pushes L1 over), the battery on all three.
		var json = scenario(true, "perfect");
		var grid = new JsonObject();
		grid.addProperty("importCapacityW", 4500);
		json.add("grid", grid);
		for (var e : json.getAsJsonArray("slots")) {
			var s = e.getAsJsonObject();
			s.addProperty("loadW", s.get("loadW").getAsDouble() + 1000);
			var a = new com.google.gson.JsonArray();
			a.add(s.get("loadW").getAsDouble());
			a.add(0);
			a.add(0);
			s.add("loadPhaseW", a);
		}
		assertTrue(batteryOverL1(Scenario.parse(json), 1500) > 0, "without the phases the battery charges past L1's fuse");
		var phases = new JsonObject();
		phases.addProperty("count", 3);
		grid.add("phases", phases);
		assertEquals(0, batteryOverL1(Scenario.parse(json), 1500));
	}

	@Test
	void thePeakReserveKeepsL1BelowTheFuse() throws Exception {
		// 9 kW is 3 kW a phase; the house on L1 and from 18 to 19 h a 3 kW peak on L1 as well
		// (4.5 kW on L1). A three-phase battery must deliver 3 x 1.5 kW for it: with a 5 kWh
		// peak reserve it does, without one it only covers the house's own use.
		var json = scenario(true, "perfect");
		var grid = new JsonObject();
		grid.addProperty("importCapacityW", 9000);
		var phases = new JsonObject();
		phases.addProperty("count", 3);
		grid.add("phases", phases);
		json.add("grid", grid);
		for (var e : json.getAsJsonArray("slots")) {
			var s = e.getAsJsonObject();
			var a = new com.google.gson.JsonArray();
			a.add(1);
			a.add(0);
			a.add(0);
			s.add("loadPhaseW", a);
			var hour = Instant.parse(s.get("start").getAsString()).plusSeconds(7200).toString().substring(11, 13);
			if (Integer.parseInt(hour) == 18) {
				s.addProperty("loadPeakW", s.get("loadW").getAsDouble() + 3000);
				s.add("peakPhaseW", a);
			}
		}
		var without = Scenario.parse(json);
		var peakWithout = Report.summary(without, new Simulation(without).run()).getAsJsonObject("ems")
				.getAsJsonArray("peakPhaseW").get(0).getAsDouble();
		assertTrue(peakWithout > 3500, "without a reserve L1 goes over: " + peakWithout);

		json.getAsJsonObject("battery").addProperty("peakReserveWh", 5000);
		var with = Scenario.parse(json);
		var sim = new Simulation(with);
		var peakWith = Report.summary(with, sim.run()).getAsJsonObject("ems").getAsJsonArray("peakPhaseW").get(0)
				.getAsDouble();
		assertTrue(peakWith <= 3000 + 1, "with the reserve L1 stays at its fuse: " + peakWith);
		assertTrue(sim.peakShavedKwh() > 0);
		assertEquals(0, sim.peakUncoveredHours(), 1e-9);
	}

	@Test
	void theMainFuseTripsPerPhase() throws Exception {
		// 9 kW over three phases is 3 kW a phase; the night's 5 kW peak entirely on L1.
		var json = scenario(true, "perfect");
		var grid = new JsonObject();
		grid.addProperty("importCapacityW", 9000);
		json.add("grid", grid);
		for (var e : json.getAsJsonArray("slots")) {
			var s = e.getAsJsonObject();
			var hour = Instant.parse(s.get("start").getAsString()).plusSeconds(7200).toString().substring(11, 13);
			if (Integer.parseInt(hour) < 6) {
				s.addProperty("loadPeakW", s.get("loadW").getAsDouble() + 5000);
				var peak = new com.google.gson.JsonArray();
				peak.add(5000);
				peak.add(0);
				peak.add(0);
				s.add("peakPhaseW", peak);
			}
		}
		var total = Report.summary(Scenario.parse(json), new Simulation(Scenario.parse(json)).run());
		assertEquals(0, total.getAsJsonObject("referenceNoBattery").get("aboveCapacityHours").getAsDouble(), 1e-9,
				"without the phases the total (5.4 kW) stays below 9 kW");
		var phases = new JsonObject();
		phases.addProperty("count", 3);
		grid.add("phases", phases);
		var sc = Scenario.parse(json);
		var summary = Report.summary(sc, new Simulation(sc).run());
		var ref = summary.getAsJsonObject("referenceNoBattery");
		// L1 carries the peak: above its 3 kW every night hour, 6 hours on 2 days
		assertEquals(12, ref.get("aboveCapacityHours").getAsDouble(), 1e-9, ref.toString());
		assertTrue(ref.getAsJsonArray("peakPhaseW").get(0).getAsDouble() >= 5000);
		assertTrue(ref.getAsJsonArray("peakPhaseW").get(1).getAsDouble() < 3000);
		assertEquals(3000, ref.get("fuseW").getAsDouble(), 1e-9);
		var overDays = 0;
		for (var entry : ref.getAsJsonObject("days").entrySet()) {
			var season = entry.getValue().getAsJsonObject();
			assertEquals(3, season.getAsJsonObject("worstDay").getAsJsonArray("phaseW").size());
			assertEquals(24, season.getAsJsonObject("gridW").getAsJsonArray("fuseMax").size());
			overDays += season.getAsJsonArray("peakDays").get(2).getAsInt() + season.getAsJsonArray("peakDays").get(3).getAsInt();
		}
		assertEquals(2, overDays);
	}

	@Test
	void aPeakWithinTheSlotKeepsItsRoomOnTheConnection() throws Exception {
		var sc = withNightPeak(6000);
		var quarters = new Simulation(sc).run();
		// Without the peak the battery charges at full power in the cheap night (above 600 W); with it
		// the night's room is 600 W, so it charges less then (or at other hours).
		var nightCharge = 0.0;
		for (var q : quarters) {
			if (q.peakExtraW() > 0) {
				assertTrue(q.gridW() + q.peakExtraW() <= 6000 + 1, "peak " + (q.gridW() + q.peakExtraW()));
				nightCharge = Math.max(nightCharge, q.batteryW());
			}
		}
		assertTrue(nightCharge <= 600 + 1, "night charging " + nightCharge);
		var summary = Report.summary(sc, quarters);
		var ems = summary.getAsJsonObject("ems");
		assertTrue(ems.get("peakImportW").getAsDouble() >= 5400, ems.toString());
		assertEquals(0, ems.get("aboveCapacityHours").getAsDouble(), 1e-9, ems.toString());
		assertEquals(0, summary.getAsJsonObject("referenceNoBattery").get("aboveCapacityHours").getAsDouble(), 1e-9);
	}

	@Test
	void hoursAboveTheConnectionCountThePeakWithinTheSlot() throws Exception {
		var sc = withNightPeak(5000);
		var summary = Report.summary(sc, new Simulation(sc).run());
		// 400 W + 5 kW peak above 5 kW: every night hour, 6 hours on 2 days.
		assertEquals(12, summary.getAsJsonObject("referenceNoBattery").get("aboveCapacityHours").getAsDouble(), 1e-9);
		// The typical days per season: the hours above add up, 24 hours per series, the battery's charge level.
		var above = 0.0;
		var seasons = 0;
		var overDays = 0;
		for (var entry : summary.getAsJsonObject("referenceNoBattery").getAsJsonObject("days").entrySet()) {
			var season = entry.getValue().getAsJsonObject();
			above += season.get("aboveHours").getAsDouble();
			seasons++;
			assertEquals(24, season.getAsJsonObject("useW").getAsJsonArray("p50").size());
			assertEquals(24, season.getAsJsonObject("gridW").getAsJsonArray("max").size());
			assertTrue(!season.has("socPct"), "no battery in the reference without one");
			// the main fuse: the worst day per hour, and the days by their highest load
			assertEquals(24, season.getAsJsonObject("worstDay").getAsJsonArray("peakW").size());
			var peakDays = season.getAsJsonArray("peakDays");
			var n = 0;
			for (var c : peakDays) {
				n += c.getAsInt();
			}
			assertEquals(season.get("days").getAsInt(), n);
			overDays += peakDays.get(2).getAsInt() + peakDays.get(3).getAsInt();
		}
		assertTrue(seasons >= 1);
		assertEquals(12, above, 1e-9);
		// 5.4 kW on a 5 kW connection (108 %) on 2 days
		assertEquals(2, overDays);
		var ems = summary.getAsJsonObject("ems").getAsJsonObject("days");
		for (var entry : ems.entrySet()) {
			assertEquals(24, entry.getValue().getAsJsonObject().getAsJsonObject("socPct").getAsJsonArray("p50").size());
		}
	}

	@Test
	void withoutBatteryTheEmsIsTheReference() throws Exception {
		var sc = Scenario.parse(scenario(false, "perfect"));
		var summary = Report.summary(sc, new Simulation(sc).run());
		assertEquals(0, summary.get("savingVsNoBatteryEur").getAsDouble(), 1e-9);
	}

	@Test
	void dayAheadPricesAreOnlyKnownFromOnePm() {
		var sc = Scenario.parse(scenario(false, "day-ahead"));
		var sim = new Simulation(sc);
		// 12:00 local (quarter 48): tomorrow's evening price is not known yet,
		// so it is the average of today's remaining ones.
		var noon = sim.knownSpot(48, 96);
		assertEquals(0.12, noon[0], 1e-9);
		assertTrue(noon[95] != 0.30 && noon[95] > 0.12, String.valueOf(noon[95]));
		// 13:00 local: tomorrow is known.
		var onePm = sim.knownSpot(52, 96);
		assertEquals(0.05, onePm[44], 1e-9); // 00:00 tomorrow
	}

	@Test
	void theLoadForecastOnlyUsesThePast() {
		var sc = Scenario.parse(scenario(false, "perfect"));
		var sim = new Simulation(sc);
		// Day 1: no history yet, the flat default.
		assertEquals(500, sim.loadForecast(0, 4)[0], 1e-9);
		// Day 2, 18:00 local: yesterday's 18:00.
		assertEquals(1500, sim.loadForecast(96 + 72, 4)[0], 1e-9);
	}
}
