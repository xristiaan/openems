package io.openems.edge.scheduling.planning.heatpump;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;

/**
 * Plans a heat pump: turns its electrical slots into heat slots per circuit,
 * lets every child plan its heat, adds the heat up per slot and converts it to
 * electricity (and, for a hybrid, gas).
 *
 * <p>
 * Version 1 (specification: Recursive aggregation): every child plans against
 * the heat pump's whole output; when the children together want more than it
 * delivers in a slot, the tap water circuit goes first and the rest is cut
 * (or, for a hybrid in capacity control, the boiler takes it). The mode per
 * slot follows from the children's plans: no heat is BLOCKED, boosted heat is
 * BOOST, else NORMAL. The children steer through their own set points, so the
 * blocking limits don't constrain them.
 */
public final class HeatPumpPlanning {

	private HeatPumpPlanning() {
	}

	/**
	 * A plan.
	 *
	 * @param summary   the electrical plan, for the DP arbitration (energy
	 *                      cost, children's costs, gas and start costs)
	 * @param modes     the heat pump's mode per slot
	 * @param electricW the heat pump's electrical power per slot, in W
	 * @param gasHeatW  the boiler's heat per slot, in W (hybrid)
	 * @param children  each child's heat plan, by id
	 */
	public record Result(PlanSummary summary, HeatPumpMode[] modes, double[] electricW, double[] gasHeatW,
			Map<String, HeatConsumer.HeatPlan> children) {
	}

	/**
	 * Plans the heat pump.
	 *
	 * @param slots     the electrical slots (prices, rest of the site, budget)
	 * @param config    the heat pump
	 * @param outdoorC  the outdoor temperature forecast, one per slot (the
	 *                      last value beyond it)
	 * @param children  the zones and buffers it serves
	 * @param priorMode the heat pump's mode in the previous slot
	 * @return the plan
	 */
	public static Result plan(List<TimeSlot> slots, HeatPumpConfig config, double[] outdoorC,
			List<HeatConsumer> children, HeatPumpMode priorMode) {
		var n = slots.size();
		var hours = TimeSlot.durationHours(slots);
		var plans = new LinkedHashMap<String, HeatConsumer.HeatPlan>();
		for (var child : children) {
			var heatSlots = heatSlots(slots, config, outdoorC, child.circuit());
			var boostLimitW = new double[n];
			for (var i = 0; i < n; i++) {
				var t = outdoor(outdoorC, i);
				boostLimitW[i] = config.gasOnly(t, slots.get(i).buyPriceEurPerKwh(),
						config.cop(child.circuit(), t, false)) ? 0 : config.maxHeatW(t);
			}
			plans.put(child.id(),
					child.planHeat(heatSlots, boostCopFactor(config, outdoorC, child.circuit()), boostLimitW));
		}

		var electricW = new double[n];
		var gasHeatW = new double[n];
		var modes = new HeatPumpMode[n];
		var costEur = new double[n];
		var modeNames = new String[n];
		var prior = priorMode;
		for (var i = 0; i < n; i++) {
			var t = outdoor(outdoorC, i);
			var slot = slots.get(i);
			var heatLeftW = config.maxHeatW(t);
			var totalHeatW = 0.0;
			var boosted = false;
			// Tap water first: it has the priority on the three-way valve.
			for (var circuit : new Circuit[] { Circuit.TAP_WATER, Circuit.SPACE_HEATING }) {
				var normalW = 0.0;
				var boostW = 0.0;
				for (var child : children) {
					if (child.circuit() != circuit) {
						continue;
					}
					var plan = plans.get(child.id());
					costEur[i] += plan.costEur()[i];
					if (plan.boost()[i]) {
						boostW += plan.heatW()[i];
					} else {
						normalW += plan.heatW()[i];
					}
				}
				var demandW = normalW + boostW;
				totalHeatW += demandW;
				boosted |= boostW > 0;
				var copNormal = config.cop(circuit, t, false);
				if (config.gasOnly(t, slot.buyPriceEurPerKwh(), copNormal)) {
					gasHeatW[i] += demandW;
					continue;
				}
				var fromHeatPumpW = Math.min(demandW, heatLeftW);
				heatLeftW -= fromHeatPumpW;
				if (config.hybrid() != null) {
					// The boiler takes the rest. The children priced it as
					// heat-pump heat: correct it to the gas price.
					var overflowW = demandW - fromHeatPumpW;
					gasHeatW[i] += overflowW;
					costEur[i] += overflowW * hours / 1000
							* (config.hybrid().heatEurPerKwh() - slot.buyPriceEurPerKwh() / copNormal);
				}
				var share = demandW > 0 ? fromHeatPumpW / demandW : 0;
				electricW[i] += share * (normalW / copNormal + boostW / config.cop(circuit, t, true));
			}
			modes[i] = electricW[i] <= 0 ? HeatPumpMode.BLOCKED : boosted ? HeatPumpMode.BOOST : HeatPumpMode.NORMAL;
			if (prior == HeatPumpMode.BLOCKED && modes[i] != HeatPumpMode.BLOCKED) {
				costEur[i] += config.startCostEur();
			}
			prior = modes[i];
			modeNames[i] = totalHeatW > 0 && electricW[i] <= 0 ? "GAS" : modes[i].name();
		}
		return new Result(new PlanSummary(electricW, costEur, modeNames, null), modes, electricW, gasHeatW, plans);
	}

	/**
	 * The heat slots of a circuit: the electrical slots in heat units. In a
	 * gas slot (hybrid) the heat costs the gas heat price and nothing on the
	 * grid; otherwise prices are divided and powers multiplied by the COP,
	 * so a child's heat cost is exactly the cost of the electricity for it.
	 *
	 * @param slots    the electrical slots
	 * @param config   the heat pump
	 * @param outdoorC the outdoor temperature forecast
	 * @param circuit  the circuit
	 * @return one heat slot per slot
	 */
	static List<TimeSlot> heatSlots(List<TimeSlot> slots, HeatPumpConfig config, double[] outdoorC,
			Circuit circuit) {
		var out = new ArrayList<TimeSlot>(slots.size());
		for (var i = 0; i < slots.size(); i++) {
			var s = slots.get(i);
			var t = outdoor(outdoorC, i);
			var cop = config.cop(circuit, t, false);
			var hybrid = config.hybrid();
			if (config.gasOnly(t, s.buyPriceEurPerKwh(), cop)) {
				var gas = hybrid.heatEurPerKwh();
				out.add(new TimeSlot(gas, gas, 0, 0, Double.MAX_VALUE, hybrid.boilerHeatW(), s.durationHours()));
				continue;
			}
			var budgetW = Math.min(Math.max(0, s.availablePowerW()) * cop, config.maxHeatW(t))
					+ (hybrid != null ? hybrid.boilerHeatW() : 0);
			out.add(new TimeSlot(s.buyPriceEurPerKwh() / cop, s.sellPriceEurPerKwh() / cop, s.restOfSiteW() * cop,
					s.curtailableW() * cop, scaled(s.exportCapacityW(), cop), budgetW, s.durationHours()));
		}
		return out;
	}

	private static double scaled(double w, double factor) {
		return w >= Double.MAX_VALUE / factor ? Double.MAX_VALUE : w * factor;
	}

	private static double outdoor(double[] outdoorC, int slot) {
		return outdoorC[Math.min(slot, outdoorC.length - 1)];
	}

	/**
	 * The COP when boosted relative to normal, at the plan's average outdoor
	 * temperature.
	 *
	 * @param config   the heat pump
	 * @param outdoorC the outdoor temperature forecast
	 * @param circuit  the circuit
	 * @return the factor (≤ 1)
	 */
	public static double boostCopFactor(HeatPumpConfig config, double[] outdoorC, Circuit circuit) {
		var mean = 0.0;
		for (var t : outdoorC) {
			mean += t / outdoorC.length;
		}
		return Math.min(1, config.cop(circuit, mean, true) / config.cop(circuit, mean, false));
	}
}
