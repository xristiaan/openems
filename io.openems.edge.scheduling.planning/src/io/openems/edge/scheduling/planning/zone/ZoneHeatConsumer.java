package io.openems.edge.scheduling.planning.zone;

import java.util.List;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.heatpump.Circuit;
import io.openems.edge.scheduling.planning.heatpump.HeatConsumer;

/**
 * A Comfort Zone heated by a central heat pump (Device Type <em>central</em>):
 * it plans its heat, not electricity. Its efficiency is 1 (a kWh of heat is a
 * kWh), the heat pump converts; BOOST costs more per kWh of heat by the heat
 * pump's boosted COP.
 *
 * @param id         the zone's id
 * @param physics    the zone's parameters; {@code nominalPowerW} and
 *                       {@code maxPowerW} are the heat its emitters
 *                       (radiators, floor) can deliver, the efficiency and
 *                       boost factor are replaced when planning
 * @param template   the planning parameters (schedule, costs, matrix); its
 *                       physics is replaced when planning
 * @param roomC      the current room temperature, in °C
 * @param priorMode  the zone's mode in the previous slot
 * @param lastResult receives the last plan, for executing it
 */
public record ZoneHeatConsumer(String id, ZonePhysicsConfig physics, ZonePlanning template, double roomC,
		ComfortZoneMode priorMode, ZonePlanning.Result[] lastResult) implements HeatConsumer {

	@Override
	public Circuit circuit() {
		return Circuit.SPACE_HEATING;
	}

	/**
	 * The planning this zone plans with for a heat pump.
	 *
	 * @param slotHours      the slot length, in hours
	 * @param boostCopFactor the boosted COP relative to normal
	 * @return the planning
	 */
	public ZonePlanning planning(double slotHours, double boostCopFactor) {
		return this.planning(slotHours, boostCopFactor, null);
	}

	/**
	 * The planning this zone plans with for a heat pump, with a limit on
	 * pre-heating.
	 *
	 * @param slotHours      the slot length, in hours
	 * @param boostCopFactor the boosted COP relative to normal
	 * @param boostLimitW    the most heat BOOST may deliver per slot, in W,
	 *                           or null
	 * @return the planning
	 */
	public ZonePlanning planning(double slotHours, double boostCopFactor, double[] boostLimitW) {
		var p = this.physics;
		var central = new ZonePhysicsConfig(p.heating(), p.capacityKwhPerK(), p.transmissionWPerK(),
				p.nominalPowerW(), p.maxPowerW(), p.minC(), p.maxC(), Efficiency.parse("", ""), p.outdoorC(),
				p.gainsW(), boostCopFactor, slotHours, boostLimitW);
		var t = this.template;
		return new ZonePlanning(central, t.matrix(), t.boostOffsetK(), t.cost(), t.endOfHorizonFactor(),
				t.setpointC(), t.scheduleC());
	}

	@Override
	public HeatPlan planHeat(List<TimeSlot> heatSlots, double boostCopFactor, double[] boostLimitW) {
		var planning = this.planning(TimeSlot.durationHours(heatSlots), boostCopFactor, boostLimitW);
		var result = planning.plan(heatSlots, this.roomC, this.priorMode);
		this.lastResult[0] = result;
		var n = heatSlots.size();
		var heatW = new double[n];
		var boost = new boolean[n];
		var cost = new double[n];
		var modes = new String[n];
		for (var i = 0; i < n; i++) {
			var slot = result.plan().slots().get(i);
			// Efficiency 1 except when boosted: energy used is heat / factor.
			var mode = slot.mode();
			heatW[i] = slot.energyUsedWh() / TimeSlot.durationHours(heatSlots)
					* (mode.isBoost() ? boostCopFactor : 1);
			boost[i] = mode.isBoost();
			cost[i] = slot.costEur();
			modes[i] = mode.name();
		}
		return new HeatPlan(heatW, boost, cost, modes);
	}
}
