package io.openems.edge.scheduling.planning.zone;

/**
 * The physical parameters of a single-node Comfort Zone (no heating slab: an
 * air conditioner or radiators).
 *
 * @param heating           true when the zone is heated, false when cooled
 * @param capacityKwhPerK   the Thermal Capacity {@code C_r}, in kWh/°C
 * @param transmissionWPerK the TransmissionFactor {@code H_ro}, in W/°C
 * @param nominalPowerW     the nominal electrical power {@code P_nominal}
 *                              (OFF, ON, FORCED), in W
 * @param maxPowerW         the maximum electrical power {@code P_max} (BOOST,
 *                              FORCED_BOOST), in W
 * @param minC              the physical limit {@code T_min}: frost
 *                              protection when heating, in °C
 * @param maxC              the physical limit {@code T_max}: overheating
 *                              protection when cooling, in °C
 * @param efficiency        the COP / EER
 * @param outdoorC          the outdoor temperature forecast, one value per
 *                              slot, in °C
 * @param gainsW            internal and solar heat gains, in W: the room
 *                              settles {@code gainsW / H_ro} above the
 *                              outdoor temperature without heating
 * @param boostEfficiencyFactor the efficiency in BOOST / FORCED_BOOST
 *                              relative to the other modes (≤ 1): a heat
 *                              pump's higher supply temperature. 1 for a
 *                              zone's own device, whose COP already
 *                              follows the room temperature
 * @param slotHours         the slot length, in hours
 * @param boostLimitW       the most heat BOOST / FORCED_BOOST may deliver,
 *                              per slot, in W, or null for no limit: a
 *                              hybrid pre-heats with its heat pump only,
 *                              never with the boiler
 */
public record ZonePhysicsConfig(boolean heating, double capacityKwhPerK, double transmissionWPerK,
		double nominalPowerW, double maxPowerW, double minC, double maxC, Efficiency efficiency,
		double[] outdoorC, double gainsW, double boostEfficiencyFactor, double slotHours, double[] boostLimitW) {

	/**
	 * A zone without a boost limit.
	 *
	 * @param heating               see the record
	 * @param capacityKwhPerK       see the record
	 * @param transmissionWPerK     see the record
	 * @param nominalPowerW         see the record
	 * @param maxPowerW             see the record
	 * @param minC                  see the record
	 * @param maxC                  see the record
	 * @param efficiency            see the record
	 * @param outdoorC              see the record
	 * @param gainsW                see the record
	 * @param boostEfficiencyFactor see the record
	 * @param slotHours             see the record
	 */
	public ZonePhysicsConfig(boolean heating, double capacityKwhPerK, double transmissionWPerK,
			double nominalPowerW, double maxPowerW, double minC, double maxC, Efficiency efficiency,
			double[] outdoorC, double gainsW, double boostEfficiencyFactor, double slotHours) {
		this(heating, capacityKwhPerK, transmissionWPerK, nominalPowerW, maxPowerW, minC, maxC, efficiency, outdoorC,
				gainsW, boostEfficiencyFactor, slotHours, null);
	}

	/**
	 * A zone without heat gains, with quarter-hour slots.
	 *
	 * @param heating           see the record
	 * @param capacityKwhPerK   see the record
	 * @param transmissionWPerK see the record
	 * @param nominalPowerW     see the record
	 * @param maxPowerW         see the record
	 * @param minC              see the record
	 * @param maxC              see the record
	 * @param efficiency        see the record
	 * @param outdoorC          see the record
	 */
	public ZonePhysicsConfig(boolean heating, double capacityKwhPerK, double transmissionWPerK,
			double nominalPowerW, double maxPowerW, double minC, double maxC, Efficiency efficiency,
			double[] outdoorC) {
		this(heating, capacityKwhPerK, transmissionWPerK, nominalPowerW, maxPowerW, minC, maxC, efficiency, outdoorC,
				0, 1, io.openems.edge.scheduling.algorithm.TimeSlot.DURATION_HOURS, null);
	}
}
