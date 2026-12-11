package io.openems.edge.scheduling.simulator;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.openems.edge.scheduling.planning.battery.BatteryPhysicsConfig;
import io.openems.edge.scheduling.planning.battery.BatteryPlanning;
import io.openems.edge.scheduling.planning.ev.EvPhysicsConfig;
import io.openems.edge.scheduling.planning.ev.EvPlanning;

/**
 * One simulation run: the site, its tariff, the planning settings and the
 * quarter-hour profiles. Read from JSON; every setting has a default, so a
 * scenario only states what differs (see {@code README.md} of this project).
 *
 * @param name     a label for the reports
 * @param zone     the local time zone (day-ahead prices, load forecast)
 * @param grid     the grid connection
 * @param tariff   how spot prices become buy and sell prices
 * @param planning the planning settings
 * @param battery  the battery, or null for none
 * @param pv       the PV system, or null for none
 * @param ev       the car and its charging sessions, or null for none
 * @param slots    the quarter-hour profiles, consecutive
 */
public record Scenario(String name, ZoneId zone, Grid grid, Tariff tariff, Planning planning, Battery battery,
		Pv pv, Ev ev, List<Slot> slots) {

	/**
	 * The slot length, from the slots' spacing: normally a quarter, an hour
	 * for fast year simulations.
	 *
	 * @return the length in hours
	 */
	public double slotHours() {
		if (this.slots.size() < 2) {
			return 0.25;
		}
		return Duration.between(this.slots.get(0).start(), this.slots.get(1).start()).getSeconds() / 3600.0;
	}

	/**
	 * The grid connection.
	 *
	 * @param importCapacityW the most the site may import, in W
	 * @param exportCapacityW the most the site may export, in W (positive)
	 */
	public record Grid(double importCapacityW, double exportCapacityW) {
	}

	/**
	 * A price rule: {@code (spot · spotFactor + add + tax) · (1 + vat/100)}.
	 *
	 * @param spotFactor   the share of the spot price passed on
	 * @param addEurPerKwh the supplier's mark-up (negative: a fee on selling)
	 * @param taxEurPerKwh the energy tax
	 * @param vatPercent   the VAT
	 */
	public record PriceRule(double spotFactor, double addEurPerKwh, double taxEurPerKwh, double vatPercent) {

		/**
		 * Applies the rule.
		 *
		 * @param spotEurPerKwh the spot price
		 * @return the price, in Euro per kWh
		 */
		public double apply(double spotEurPerKwh) {
			return (spotEurPerKwh * this.spotFactor + this.addEurPerKwh + this.taxEurPerKwh)
					* (1 + this.vatPercent / 100);
		}
	}

	/** What the planner knows of future prices. */
	public enum PriceKnowledge {
		/** Like the real market: tomorrow's prices only from 13:00 local. */
		DAY_AHEAD,
		/** Every price of the horizon. */
		PERFECT
	}

	/**
	 * The tariff.
	 *
	 * @param buy                   buying from the grid
	 * @param sell                  selling to the grid
	 * @param knowledge             what the planner knows of future prices
	 * @param fallbackSpotEurPerKwh the spot price assumed where none is known
	 *                                  yet, or null for the average of the
	 *                                  known ones
	 */
	public record Tariff(PriceRule buy, PriceRule sell, PriceKnowledge knowledge, Double fallbackSpotEurPerKwh) {
	}

	/** How the planner forecasts the site's own consumption. */
	public enum LoadForecast {
		/** The average of the same quarter on the previous days. */
		PREVIOUS_DAYS,
		/** The actual consumption (an upper bound for what planning can do). */
		PERFECT,
		/** A flat value, like the Pi's base load setting. */
		FLAT
	}

	/** How often the planner plans. */
	public enum Replan {
		/** Every slot, like the DP Controller on the Pi. */
		EVERY_SLOT,
		/**
		 * Once a day at {@code replanHourLocal}, up to the end of the known
		 * prices, the plan then executed slot by slot (and on a car's arrival
		 * or departure): an advice mode, much faster.
		 */
		DAILY
	}

	/** How the planner forecasts PV. */
	public enum PvForecast {
		/** The actual production. */
		PERFECT,
		/** The scenario's {@code pvForecastW} column (else the actual). */
		COLUMN
	}

	/**
	 * The planning settings, the same as the DP Controller's on the Pi.
	 *
	 * @param horizonSlots                 the slots planned ahead
	 * @param maxRounds                    the arbitration rounds at most
	 * @param convergenceThresholdFraction when arbitration has converged
	 * @param loadForecast                 how consumption is forecast
	 * @param loadForecastDays             the days averaged for
	 *                                         {@link LoadForecast#PREVIOUS_DAYS}
	 * @param flatLoadW                    the flat load, and the forecast
	 *                                         while there is no history yet
	 * @param pvForecast                   how PV is forecast
	 * @param replan                       how often it plans
	 * @param replanHourLocal              with {@link Replan#DAILY}: the
	 *                                         local hour it plans at
	 */
	public record Planning(int horizonSlots, int maxRounds, double convergenceThresholdFraction,
			LoadForecast loadForecast, int loadForecastDays, double flatLoadW, PvForecast pvForecast,
			Replan replan, int replanHourLocal) {
	}

	/**
	 * The battery.
	 *
	 * @param settings   its planning parameters
	 * @param initialSoc the SoC at the start, as a fraction
	 */
	public record Battery(BatteryPlanning.Settings settings, double initialSoc) {
	}

	/**
	 * The PV system.
	 *
	 * @param inverterRatedW       the inverter's rated power, in W
	 * @param pFracMin             the lowest controllable output, as a
	 *                                 fraction of the rated power
	 * @param pFracMax             the highest controllable output, as a
	 *                                 fraction of the rated power
	 * @param curtailmentSupported whether the inverter can be limited
	 */
	public record Pv(double inverterRatedW, double pFracMin, double pFracMax, boolean curtailmentSupported) {
	}

	/**
	 * The car on its charger.
	 *
	 * @param settings   its planning parameters
	 * @param controlled whether the EMS plans its charging; false: it
	 *                       charges at full power from plug-in, as in the
	 *                       references
	 * @param sessions   the charging sessions, in time order
	 */
	public record Ev(EvPlanning.Settings settings, boolean controlled, List<EvSession> sessions) {
	}

	/**
	 * One charging session: the car is plugged in from {@code arrive} until
	 * {@code depart}. The planner knows the departure and target from the
	 * moment the car arrives (as set on the Home Automation Platform).
	 *
	 * @param arrive       when the car is plugged in
	 * @param depart       when it leaves
	 * @param socAtArrival its SoC when plugged in
	 * @param targetSoc    the SoC wanted at the departure
	 */
	public record EvSession(Instant arrive, Instant depart, double socAtArrival, double targetSoc) {
	}

	/**
	 * One quarter hour of the profiles.
	 *
	 * @param start         the start of the quarter
	 * @param loadW         the site's own consumption (without battery, PV
	 *                          and the car), in W
	 * @param pvW           what PV could produce uncurtailed, in W
	 * @param spotEurPerKwh the spot price
	 * @param pvForecastW   the PV forecast made the day before, or null
	 */
	public record Slot(Instant start, double loadW, double pvW, double spotEurPerKwh, Double pvForecastW) {
	}

	/**
	 * Reads a scenario.
	 *
	 * @param json the scenario as JSON
	 * @return the scenario
	 * @throws IllegalArgumentException if it is incomplete or inconsistent
	 */
	public static Scenario parse(JsonObject json) {
		final var name = str(json, "name", "scenario");
		final var zone = ZoneId.of(str(json, "timeZone", "Europe/Amsterdam"));

		var g = obj(json, "grid");
		final var grid = new Grid(num(g, "importCapacityW", 17_250), num(g, "exportCapacityW", 17_250));

		var t = obj(json, "tariff");
		var fallback = t.has("fallbackSpotEurPerKwh") && !t.get("fallbackSpotEurPerKwh").isJsonNull()
				? t.get("fallbackSpotEurPerKwh").getAsDouble()
				: null;
		final var tariff = new Tariff(priceRule(obj(t, "buy")), priceRule(obj(t, "sell")),
				PriceKnowledge.valueOf(enumName(t, "priceKnowledge", "day-ahead")), fallback);

		var p = obj(json, "planning");
		final var planning = new Planning((int) num(p, "horizonSlots", 96), (int) num(p, "maxRounds", 4),
				num(p, "convergenceThresholdFraction", 0.05),
				LoadForecast.valueOf(enumName(p, "loadForecast", "previous-days")),
				(int) num(p, "loadForecastDays", 7), num(p, "flatLoadW", 500),
				PvForecast.valueOf(enumName(p, "pvForecast", "perfect")),
				Replan.valueOf(enumName(p, "replan", "every-slot")), (int) num(p, "replanHourLocal", 13));

		final var battery = json.has("battery") && !json.get("battery").isJsonNull() ? battery(obj(json, "battery"))
				: null;
		final var pv = json.has("pv") && !json.get("pv").isJsonNull() ? pv(obj(json, "pv")) : null;
		final var ev = json.has("ev") && !json.get("ev").isJsonNull() ? ev(obj(json, "ev")) : null;

		var slots = new ArrayList<Slot>();
		if (!json.has("slots")) {
			throw new IllegalArgumentException("The scenario has no slots");
		}
		for (JsonElement e : json.getAsJsonArray("slots")) {
			var s = e.getAsJsonObject();
			var forecast = s.has("pvForecastW") && !s.get("pvForecastW").isJsonNull()
					? s.get("pvForecastW").getAsDouble()
					: null;
			slots.add(new Slot(Instant.parse(str(s, "start", null)), num(s, "loadW", 0), num(s, "pvW", 0),
					num(s, "spotEurPerKwh", Double.NaN), forecast));
		}
		checkSlots(slots);
		return new Scenario(name, zone, grid, tariff, planning, battery, pv, ev, List.copyOf(slots));
	}

	private static Battery battery(JsonObject b) {
		var physics = new BatteryPhysicsConfig(//
				num(b, "capacityWh", 10_000), //
				num(b, "socMinNormal", 0.10), num(b, "socMaxNormal", 0.90), //
				num(b, "socMinSafe", 0.05), num(b, "socMaxSafe", 0.95), //
				num(b, "cRateOnCharge", 0.5), num(b, "cRateOnDischarge", 0.5), //
				num(b, "cRateBoostCharge", 0.5), num(b, "cRateBoostDischarge", 0.5), //
				num(b, "cRateForcedCharge", 0.5), num(b, "cRateForcedDischarge", 0.5), //
				num(b, "cRateForcedBoostCharge", 0.5), num(b, "cRateForcedBoostDischarge", 1.0), //
				num(b, "chargeEfficiency", 0.95), num(b, "dischargeEfficiency", 0.95), //
				num(b, "degradationCostEurPerKwh", 0.03), num(b, "degradationCostBoostMultiplier", 2.0), //
				!b.has("gridCharging") || b.get("gridCharging").getAsBoolean(), //
				!b.has("gridDischarge") || b.get("gridDischarge").getAsBoolean());
		var settings = new BatteryPlanning.Settings(physics, num(b, "deviationCostEurPerKwh", 0.05),
				num(b, "endOfHorizonValueFactor", 1.0));
		return new Battery(settings, num(b, "initialSoc", 0.5));
	}

	private static Ev ev(JsonObject e) {
		var physics = new EvPhysicsConfig(num(e, "capacityWh", 60_000), (int) num(e, "phases", 3),
				num(e, "minCurrentA", 6), num(e, "maxCurrentA", 16), num(e, "voltageV", 230),
				num(e, "chargeEfficiency", 0.9), num(e, "chargeLimitSoc", 1.0), num(e, "taperSoc", 0.9));
		var settings = new EvPlanning.Settings(physics, num(e, "deadlineMissedCostEurPerKwh", 0.50),
				num(e, "extraChargeValueFactor", 0.5), (int) num(e, "minSlotsInMode", 2), num(e, "startCostEur", 0));
		var sessions = new ArrayList<EvSession>();
		if (e.has("sessions")) {
			for (JsonElement el : e.getAsJsonArray("sessions")) {
				var s = el.getAsJsonObject();
				var session = new EvSession(Instant.parse(str(s, "arrive", null)), Instant.parse(str(s, "depart", null)),
						num(s, "socAtArrival", 0.3), num(s, "targetSoc", 0.8));
				if (!session.depart().isAfter(session.arrive())) {
					throw new IllegalArgumentException("EV session " + session.arrive() + " departs before it arrives");
				}
				sessions.add(session);
			}
		}
		sessions.sort((a, b) -> a.arrive().compareTo(b.arrive()));
		return new Ev(settings, !e.has("controlled") || e.get("controlled").getAsBoolean(), List.copyOf(sessions));
	}

	private static Pv pv(JsonObject p) {
		return new Pv(num(p, "inverterRatedW", 4_000), num(p, "pFracMin", 0.05), num(p, "pFracMax", 1.0),
				!p.has("curtailmentSupported") || p.get("curtailmentSupported").getAsBoolean());
	}

	private static PriceRule priceRule(JsonObject r) {
		return new PriceRule(num(r, "spotFactor", 1), num(r, "addEurPerKwh", 0), num(r, "taxEurPerKwh", 0),
				num(r, "vatPercent", 0));
	}

	private static void checkSlots(List<Slot> slots) {
		if (slots.isEmpty()) {
			throw new IllegalArgumentException("The scenario has no slots");
		}
		for (var i = 0; i < slots.size(); i++) {
			var s = slots.get(i);
			if (Double.isNaN(s.spotEurPerKwh())) {
				throw new IllegalArgumentException("Slot " + s.start() + " has no spotEurPerKwh");
			}
			// Normally quarters; any constant spacing is the slot length.
			if (i > 1 && !Duration.between(slots.get(i - 1).start(), s.start())
					.equals(Duration.between(slots.get(0).start(), slots.get(1).start()))) {
				throw new IllegalArgumentException("Slot " + s.start() + " does not follow at the same spacing");
			}
		}
	}

	private static JsonObject obj(JsonObject json, String key) {
		return json.has(key) && json.get(key).isJsonObject() ? json.getAsJsonObject(key) : new JsonObject();
	}

	private static double num(JsonObject json, String key, double fallback) {
		return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsDouble() : fallback;
	}

	private static String str(JsonObject json, String key, String fallback) {
		if (json.has(key) && !json.get(key).isJsonNull()) {
			return json.get(key).getAsString();
		}
		if (fallback == null) {
			throw new IllegalArgumentException("Missing '" + key + "'");
		}
		return fallback;
	}

	private static String enumName(JsonObject json, String key, String fallback) {
		return str(json, key, fallback).trim().toUpperCase().replace('-', '_');
	}
}
