package io.openems.edge.scheduling.simulator;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.openems.edge.scheduling.planning.battery.BatteryPhysicsConfig;
import io.openems.edge.scheduling.planning.battery.BatteryPlanning;
import io.openems.edge.scheduling.planning.battery.PeakReserve;
import io.openems.edge.scheduling.planning.ev.EvPhysicsConfig;
import io.openems.edge.scheduling.planning.ev.EvPlanning;
import io.openems.edge.scheduling.planning.heatpump.HeatPumpConfig;
import io.openems.edge.scheduling.planning.heatpump.HeatingCurve;
import io.openems.edge.scheduling.planning.heatpump.Hybrid;
import io.openems.edge.scheduling.planning.zone.Efficiency;
import io.openems.edge.scheduling.planning.zone.ZonePlanning;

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
 * @param heatPump the heat pump and the zones it heats, or null for none
 * @param slots    the quarter-hour profiles, consecutive
 */
public record Scenario(String name, ZoneId zone, Grid grid, Tariff tariff, Planning planning, Battery battery,
		Pv pv, Ev ev, HeatPump heatPump, List<Slot> slots) {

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
	 * @param phases          which device is on which phase, or null (then only
	 *                            the total is known)
	 */
	public record Grid(double importCapacityW, double exportCapacityW, Phases phases) {

		/**
		 * The most one phase may import: the main fuse.
		 *
		 * @return in W
		 */
		public double phaseCapacityW() {
			return this.phases == null ? this.importCapacityW : this.importCapacityW / this.phases.count();
		}
	}

	/**
	 * The connection's phases (2026-12-30): a main fuse trips per phase, and the
	 * load is often spread unevenly over them. Per device its share of each phase
	 * (three numbers that add up to 1); the house's consumption per phase comes
	 * with each slot (Slot.loadPhaseW). Only reported: the planning still limits
	 * the total.
	 *
	 * @param count    1 or 3
	 * @param pv       the PV's shares (its inverters' phases)
	 * @param battery  the battery's shares
	 * @param ev       the car charger's shares
	 * @param heatPump the heat pump's shares
	 */
	public record Phases(int count, double[] pv, double[] battery, double[] ev, double[] heatPump) {

		/** Spread evenly over three phases. */
		public static final double[] EVEN = { 1.0 / 3, 1.0 / 3, 1.0 / 3 };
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
	 * @param initialSoc      the SoC at the start, as a fraction
	 * @param selfConsumption the battery is not planned but runs for self-consumption
	 *                        (charge from surplus, discharge into the demand), while the
	 *                        EMS still plans the other resources (heat pump, car, PV)
	 */
	public record Battery(BatteryPlanning.Settings settings, double initialSoc, boolean selfConsumption,
			PeakReserve reserve, BatteryPhysicsConfig physics) {

		/** Without a peak reserve. */
		public Battery(BatteryPlanning.Settings settings, double initialSoc, boolean selfConsumption) {
			this(settings, initialSoc, selfConsumption, PeakReserve.NONE, settings.physics());
		}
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
	 * The heat pump and the zones it heats.
	 *
	 * @param config     its parameters
	 * @param controlled whether the EMS plans it; false: the zones follow
	 *                       their schedule (a plain thermostat), as in the
	 *                       references
	 * @param zones      the zones it heats
	 * @param backups    electric backup heaters (heating elements): they
	 *                       deliver what the heat pump (and a hybrid's
	 *                       boiler) can't
	 */
	public record HeatPump(HeatPumpConfig config, boolean controlled, List<HeatZone> zones, List<Backup> backups) {
	}

	/**
	 * An electric backup heater of the heat pump's zones.
	 *
	 * @param id         its id
	 * @param heatW      the heat it can deliver, in W
	 * @param efficiency heat per electricity (1 for a heating element)
	 * @param recovery   also when the heat pump could hold the zones but is
	 *                       catching up (after the night set-back); false:
	 *                       only what the heat pump can't hold at this
	 *                       outdoor temperature (a controller that waits)
	 */
	public record Backup(String id, double heatW, double efficiency, boolean recovery) {
	}

	/**
	 * A zone heated by the heat pump.
	 *
	 * @param id                 its id
	 * @param heatLossWPerK      the heat loss {@code H}, in W/K
	 * @param capacityKwhPerK    the thermal capacity {@code C}, in kWh/K
	 * @param gainsW             internal and solar gains, in W
	 * @param emitterW           the heat its radiators (floor) can deliver,
	 *                               in W
	 * @param minC               the lowest allowed temperature, in °C
	 * @param maxC               the highest, in °C
	 * @param initialC           the temperature at the start, in °C
	 * @param boostOffsetK       how far BOOST pre-heats past the target, in K
	 * @param cost               the deviation cost
	 * @param endOfHorizonFactor what stored heat at the end is worth
	 * @param schedule           the target temperatures
	 * @param solarAreaM2        the sun on the zone: gains of this many m² times
	 *                               the slot's global irradiance (a pool's water
	 *                               surface times its absorptance), 0 for none
	 * @param priority           who gets heat first when there is not enough: 0
	 *                               first (the house), higher later (a pool)
	 * @param countsComfort      whether its degree hours below target count in
	 *                               the comfort figure (not for a pool)
	 */
	public record HeatZone(String id, double heatLossWPerK, double capacityKwhPerK, double gainsW, double emitterW,
			double minC, double maxC, double initialC, double boostOffsetK, ZonePlanning.DeviationCost cost,
			double endOfHorizonFactor, Schedule schedule, double solarAreaM2, int priority, boolean countsComfort) {

		/**
		 * The gains at an irradiance.
		 *
		 * @param ghiWm2 the global irradiance, in W/m², NaN for none
		 * @return the gains, in W
		 */
		public double gainsW(double ghiWm2) {
			return this.gainsW + (Double.isNaN(ghiWm2) ? 0 : this.solarAreaM2 * ghiWm2);
		}

		/**
		 * The outdoor temperature at which the zone's constant-gain physics loses
		 * what it really loses with the sun on it: the sol-air temperature
		 * {@code outdoor + sun / H}.
		 *
		 * @param outdoorC the outdoor temperature, in °C
		 * @param ghiWm2   the global irradiance, in W/m², NaN for none
		 * @return the effective outdoor temperature, in °C
		 */
		public double solAirC(double outdoorC, double ghiWm2) {
			if (this.solarAreaM2 <= 0 || Double.isNaN(ghiWm2) || this.heatLossWPerK <= 0) {
				return outdoorC;
			}
			return outdoorC + this.solarAreaM2 * ghiWm2 / this.heatLossWPerK;
		}

		/**
		 * The effective outdoor temperature with free heat on top of the sun:
		 * {@code solAirC + heat / H}, so the zone's constant-gain physics takes it.
		 *
		 * @param outdoorC the outdoor temperature, in °C
		 * @param ghiWm2   the global irradiance, in W/m², NaN for none
		 * @param heatW    the free heat into the zone (Slot.zoneHeatW), in W
		 * @return the effective outdoor temperature, in °C
		 */
		public double effectiveOutdoorC(double outdoorC, double ghiWm2, double heatW) {
			var c = this.solAirC(outdoorC, ghiWm2);
			return heatW > 0 && this.heatLossWPerK > 0 ? c + heatW / this.heatLossWPerK : c;
		}
	}

	/**
	 * A day / night schedule.
	 *
	 * @param dayC           the target during the day, in °C
	 * @param nightC         the target at night, in °C
	 * @param dayFromMinutes the day's start, in minutes after local midnight
	 * @param dayToMinutes   the day's end, in minutes after local midnight
	 * @param fixedSeason    no heating from May to September (as in the
	 *                           Rekenmodule)
	 * @param offSeasonC     the target outside the heating season, in °C
	 * @param fromMonth      with toMonth: heated only from this month (1-12)
	 *                           to toMonth, inclusive (a pool's season, May to
	 *                           September; may wrap the year), 0 for all year
	 * @param toMonth        the season's last month
	 */
	public record Schedule(double dayC, double nightC, int dayFromMinutes, int dayToMinutes, boolean fixedSeason,
			double offSeasonC, int fromMonth, int toMonth) {

		/**
		 * Whether a month is in the season of {@code fromMonth} to
		 * {@code toMonth}.
		 *
		 * @param month the month, 1-12
		 * @return true in the season (always without one)
		 */
		boolean inSeason(int month) {
			if (this.fromMonth < 1 || this.toMonth < 1) {
				return true;
			}
			return this.fromMonth <= this.toMonth ? month >= this.fromMonth && month <= this.toMonth
					: month >= this.fromMonth || month <= this.toMonth;
		}

		/**
		 * The target at a moment.
		 *
		 * @param at   the moment
		 * @param zone the local time zone
		 * @return the target, in °C
		 */
		public double targetC(Instant at, ZoneId zone) {
			var local = at.atZone(zone);
			var month = local.getMonthValue();
			if (this.fixedSeason && month >= 5 && month <= 9 || !this.inSeason(month)) {
				return this.offSeasonC;
			}
			var minutes = local.getHour() * 60 + local.getMinute();
			return minutes >= this.dayFromMinutes && minutes < this.dayToMinutes ? this.dayC : this.nightC;
		}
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
	 * @param outdoorC      the outdoor temperature, in °C, or null
	 * @param outdoorForecastC the outdoor temperature forecast made the day
	 *                          before, in °C, or null (then the actual)
	 * @param ghiWm2        the global horizontal irradiance, in W/m², or null
	 *                          (the sun on a zone with a solar area, perfect
	 *                          forecast)
	 * @param loadPeakW     the highest consumption within the slot, in W, or
	 *                          null (then loadW): a short peak (a sauna heating
	 *                          up for half an hour) that the slot's average hides
	 * @param zoneHeatW     free heat into a heat zone, in W, by the zone's id, or
	 *                          null: solar collectors' heat through a buffer (into
	 *                          a pool's water, the house), perfect forecast
	 * @param loadPhaseW    loadW per phase (L1, L2, L3), or null (then evenly)
	 * @param peakPhaseW    the peak above loadW per phase, or null (then as
	 *                          loadPhaseW)
	 */
	public record Slot(Instant start, double loadW, double pvW, double spotEurPerKwh, Double pvForecastW,
			Double outdoorC, Double outdoorForecastC, Double ghiWm2, Double loadPeakW, Map<String, Double> zoneHeatW,
			double[] loadPhaseW, double[] peakPhaseW) {

		/**
		 * The free heat into a zone.
		 *
		 * @param zoneId the zone's id
		 * @return the heat, in W, 0 for none
		 */
		public double zoneHeatW(String zoneId) {
			return this.zoneHeatW == null ? 0 : this.zoneHeatW.getOrDefault(zoneId, 0.0);
		}

		/**
		 * What the consumption rises above its average within the slot.
		 *
		 * @return the peak above loadW, in W, at least 0
		 */
		public double peakExtraW() {
			return this.loadPeakW == null ? 0 : Math.max(0, this.loadPeakW - this.loadW);
		}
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
		final var grid = new Grid(num(g, "importCapacityW", 17_250), num(g, "exportCapacityW", 17_250), phases(g));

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
		final var heatPump = json.has("heatPump") && !json.get("heatPump").isJsonNull()
				? heatPump(obj(json, "heatPump"))
				: null;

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
					num(s, "spotEurPerKwh", Double.NaN), forecast, optional(s, "outdoorC"),
					optional(s, "outdoorForecastC"), optional(s, "ghiWm2"), optional(s, "loadPeakW"),
					zoneHeat(s), triple(s, "loadPhaseW"), triple(s, "peakPhaseW")));
		}
		checkSlots(slots);
		if (heatPump != null && slots.stream().anyMatch(s -> s.outdoorC() == null)) {
			throw new IllegalArgumentException("A heat pump needs outdoorC in every slot");
		}
		return new Scenario(name, zone, grid, tariff, planning, battery, pv, ev, heatPump, List.copyOf(slots));
	}

	private static double[] triple(JsonObject json, String key) {
		if (!json.has(key) || !json.get(key).isJsonArray()) {
			return null;
		}
		var a = json.getAsJsonArray(key);
		if (a.size() != 3) {
			throw new IllegalArgumentException(key + " needs three values (L1, L2, L3)");
		}
		return new double[] { a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble() };
	}

	private static Phases phases(JsonObject grid) {
		if (!grid.has("phases") || !grid.get("phases").isJsonObject()) {
			return null;
		}
		var p = grid.getAsJsonObject("phases");
		var count = (int) num(p, "count", 3);
		if (count != 1 && count != 3) {
			throw new IllegalArgumentException("grid.phases.count must be 1 or 3");
		}
		return new Phases(count, shares(p, "pv"), shares(p, "battery"), shares(p, "ev"), shares(p, "heatPump"));
	}

	private static double[] shares(JsonObject p, String key) {
		var s = triple(p, key);
		if (s == null) {
			return Phases.EVEN;
		}
		var sum = s[0] + s[1] + s[2];
		return sum > 0 ? new double[] { s[0] / sum, s[1] / sum, s[2] / sum } : Phases.EVEN;
	}

	private static Map<String, Double> zoneHeat(JsonObject s) {
		if (!s.has("zoneHeatW") || s.get("zoneHeatW").isJsonNull()) {
			return null;
		}
		var map = new HashMap<String, Double>();
		for (var e : s.getAsJsonObject("zoneHeatW").entrySet()) {
			map.put(e.getKey(), e.getValue().getAsDouble());
		}
		return map;
	}

	private static Double optional(JsonObject json, String key) {
		return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsDouble() : null;
	}

	private static HeatPump heatPump(JsonObject h) {
		Hybrid hybrid = null;
		if (h.has("hybrid") && !h.get("hybrid").isJsonNull()) {
			var y = obj(h, "hybrid");
			hybrid = new Hybrid(num(y, "boilerHeatW", 24_000), num(y, "efficiency", 0.9),
					num(y, "gasEurPerM3", 1.40) / num(y, "kwhPerM3", 9.77),
					Hybrid.Control.valueOf(enumName(y, "control", "capacity")), optional(y, "switchTemperatureC"));
		}
		var d = obj(h, "defrost");
		final var config = new HeatPumpConfig(Efficiency.parse(str(h, "copPoints", "7/35=4.0, 2/35=3.4, -7/35=2.6"), ""),
				HeatingCurve.parse(str(h, "heatingCurve", "-10=45, 15=25")), num(h, "tapSupplyC", 55),
				num(h, "boostOffsetK", 2), num(h, "maxHeatW", 6_000), num(h, "heatPerK", 0.02),
				num(d, "factor", 0.9), num(d, "fromC", -5), num(d, "toC", 5), num(h, "startCostEur", 0.05), hybrid);
		var zones = new ArrayList<HeatZone>();
		if (h.has("zones")) {
			for (JsonElement el : h.getAsJsonArray("zones")) {
				var z = el.getAsJsonObject();
				var s = obj(z, "schedule");
				var schedule = new Schedule(num(s, "dayC", 20), num(s, "nightC", 18),
						minutes(str(s, "dayFrom", "07:00")), minutes(str(s, "dayTo", "22:00")),
						"fixed".equals(str(s, "season", "all-year")), num(s, "offSeasonC", 12),
						(int) num(s, "fromMonth", 0), (int) num(s, "toMonth", 0));
				var c = obj(z, "deviationCost");
				var cost = new ZonePlanning.DeviationCost(num(c, "aBelow", 0.50), num(c, "bBelow", 0.50),
						num(c, "aAbove", 0.05), num(c, "bAbove", 0.05));
				zones.add(new HeatZone(str(z, "id", "zone" + zones.size()), num(z, "heatLossWPerK", 150),
						num(z, "capacityKwhPerK", 6), num(z, "gainsW", 0), num(z, "emitterW", 10_000),
						num(z, "minC", 12), num(z, "maxC", 24), num(z, "initialC", 19), num(z, "boostOffsetK", 1.5), cost,
						num(z, "endOfHorizonFactor", 0.5), schedule, num(z, "solarAreaM2", 0),
						(int) num(z, "priority", 0), !z.has("countsComfort") || z.get("countsComfort").getAsBoolean()));
			}
		}
		if (zones.isEmpty()) {
			throw new IllegalArgumentException("The heat pump has no zones");
		}
		var backups = new ArrayList<Backup>();
		if (h.has("backups")) {
			for (JsonElement el : h.getAsJsonArray("backups")) {
				var b = el.getAsJsonObject();
				backups.add(new Backup(str(b, "id", "backup" + backups.size()), num(b, "heatW", 0),
						num(b, "efficiency", 1), b.has("recovery") && b.get("recovery").getAsBoolean()));
			}
		}
		return new HeatPump(config, !h.has("controlled") || h.get("controlled").getAsBoolean(), List.copyOf(zones),
				List.copyOf(backups));
	}

	private static int minutes(String hhmm) {
		var parts = hhmm.split(":");
		return Integer.parseInt(parts[0].trim()) * 60 + Integer.parseInt(parts[1].trim());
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
		// The peak reserve (2027-01-01, PeakReserve, shared with the controller): the planning sees
		// the normal band raised by it.
		var reserve = new PeakReserve(num(b, "peakReserveWh", 0) / 1000);
		var settings = new BatteryPlanning.Settings(reserve.planned(physics), num(b, "deviationCostEurPerKwhH", 0.20),
				num(b, "endOfHorizonValueFactor", 1.0));
		return new Battery(settings, num(b, "initialSoc", 0.5),
				b.has("selfConsumption") && b.get("selfConsumption").getAsBoolean(), reserve, physics);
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
