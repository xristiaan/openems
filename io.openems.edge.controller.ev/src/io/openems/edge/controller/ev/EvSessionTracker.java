package io.openems.edge.controller.ev;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * The charging session as the controller knows it: from the plug-in, with the
 * default departure, and the SoC (reported by the charger, or estimated from
 * the session energy and the assumed SoC at plug-in). Plain Java, tested
 * without OpenEMS.
 */
final class EvSessionTracker {

	private Instant departure;

	/**
	 * Updates with the plug state.
	 *
	 * @param now       the time
	 * @param plugged   whether a car is plugged in
	 * @param departure the default departure time
	 * @param zone      the local zone
	 */
	void update(Instant now, boolean plugged, LocalTime departure, ZoneId zone) {
		if (!plugged) {
			this.departure = null;
			return;
		}
		if (this.departure == null) {
			this.departure = nextDeparture(now, departure, zone);
		}
	}

	/**
	 * Whether a session runs.
	 *
	 * @return true if a car is plugged in
	 */
	boolean active() {
		return this.departure != null;
	}

	/**
	 * The first slot the car is gone, counted from the slot {@code now} is in.
	 *
	 * @param now         the time
	 * @param slotSeconds the slot length
	 * @return the slot, at least 1
	 */
	int departureSlot(Instant now, long slotSeconds) {
		var slotStart = Math.floorDiv(now.getEpochSecond(), slotSeconds) * slotSeconds;
		var seconds = this.departure.getEpochSecond() - slotStart;
		return (int) Math.max(1, Math.floorDiv(seconds, slotSeconds));
	}

	/**
	 * The next departure after a plug-in: today's time if it is at least an
	 * hour ahead, else tomorrow's.
	 *
	 * @param now       the time of the plug-in
	 * @param departure the departure time
	 * @param zone      the local zone
	 * @return the departure
	 */
	static Instant nextDeparture(Instant now, LocalTime departure, ZoneId zone) {
		var local = ZonedDateTime.ofInstant(now, zone);
		var today = local.with(departure);
		var d = Duration.between(local, today).compareTo(Duration.ofHours(1)) >= 0 ? today : today.plusDays(1);
		return d.toInstant();
	}

	/**
	 * The car's SoC.
	 *
	 * @param reportedPercent  the charger's value, or null
	 * @param sessionEnergyWh  the session's energy, or null
	 * @param socAtArrival     the assumed SoC at plug-in, 0-1
	 * @param capacityWh       the battery
	 * @param chargeEfficiency grid to battery
	 * @param chargeLimit      the car's limit, 0-1
	 * @return the SoC, 0-1
	 */
	static double soc(Integer reportedPercent, Long sessionEnergyWh, double socAtArrival, double capacityWh,
			double chargeEfficiency, double chargeLimit) {
		if (reportedPercent != null) {
			return Math.max(0, Math.min(1, reportedPercent / 100.0));
		}
		var energy = sessionEnergyWh == null ? 0 : sessionEnergyWh;
		return Math.min(chargeLimit, socAtArrival + energy * chargeEfficiency / capacityWh);
	}
}
