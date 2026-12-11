package io.openems.edge.scheduling.planning.heatpump;

import java.util.List;

import io.openems.edge.scheduling.algorithm.TimeSlot;

/**
 * A child of the heat pump: a zone or buffer that plans the heat it needs.
 * The heat pump doesn't know what it is, only its circuit.
 *
 * <p>
 * The child plans in heat: its slots' prices are per kWh of heat (the
 * electricity price divided by the COP, or the gas heat price), their
 * budget is the heat available, and the rest of the site's power is in heat
 * units too, so the cost of its heat is exactly the cost of the heat pump's
 * electricity for it.
 */
public interface HeatConsumer {

	/**
	 * The child's id.
	 *
	 * @return the id
	 */
	String id();

	/**
	 * The circuit it is on.
	 *
	 * @return the circuit
	 */
	Circuit circuit();

	/**
	 * Plans the heat this child needs.
	 *
	 * @param heatSlots      the slots in heat units
	 * @param boostCopFactor the COP when boosted relative to normal (≤ 1):
	 *                           the extra cost of storing heat
	 * @param boostLimitW    the most heat pre-heating (BOOST) may take per
	 *                           slot, in W: the heat pump's own capacity, as
	 *                           a hybrid's boiler never pre-heats
	 * @return the plan
	 */
	HeatPlan planHeat(List<TimeSlot> heatSlots, double boostCopFactor, double[] boostLimitW);

	/**
	 * A child's heat plan.
	 *
	 * @param heatW   the heat per slot, in W
	 * @param boost   per slot, whether the heat is at the boosted supply
	 *                    temperature
	 * @param costEur per slot, the child's cost: its heat at the slot's heat
	 *                    price plus its own costs (comfort, deadline)
	 * @param modes   per slot, the child's mode, for reporting
	 */
	record HeatPlan(double[] heatW, boolean[] boost, double[] costEur, String[] modes) {
	}
}
