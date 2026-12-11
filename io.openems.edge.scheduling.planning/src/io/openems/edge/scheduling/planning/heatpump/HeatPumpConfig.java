package io.openems.edge.scheduling.planning.heatpump;

import io.openems.edge.scheduling.planning.zone.Efficiency;

/**
 * The heat pump's parameters.
 *
 * @param cop               the COP from datasheet points (Carnot fraction)
 * @param curve             the space heating circuit's heating curve
 * @param tapSupplyC        the tap water circuit's supply temperature, in °C
 * @param boostOffsetK      how much BOOST raises the supply temperatures, in K
 * @param maxHeatW          the heat output at 7 °C outdoor, in W
 * @param heatPerK          how the heat output changes per K outdoor (a
 *                              fraction, e.g. 0.02), clamped between 0.6 and
 *                              1.1 of {@code maxHeatW}
 * @param defrostFactor     the COP factor between {@code defrostFromC} and
 *                              {@code defrostToC} (ice on the outdoor coil)
 * @param defrostFromC      the defrost range's lower end, in °C
 * @param defrostToC        the defrost range's upper end, in °C
 * @param startCostEur      the wear cost of one compressor start
 * @param hybrid            the gas boiler, or null
 */
public record HeatPumpConfig(Efficiency cop, HeatingCurve curve, double tapSupplyC, double boostOffsetK,
		double maxHeatW, double heatPerK, double defrostFactor, double defrostFromC, double defrostToC,
		double startCostEur, Hybrid hybrid) {

	/**
	 * The supply temperature of a circuit.
	 *
	 * @param circuit  the circuit
	 * @param outdoorC the outdoor temperature, in °C
	 * @param boost    whether boosted
	 * @return the supply temperature, in °C
	 */
	public double supplyC(Circuit circuit, double outdoorC, boolean boost) {
		var base = circuit == Circuit.TAP_WATER ? this.tapSupplyC : this.curve.supplyC(outdoorC);
		return base + (boost ? this.boostOffsetK : 0);
	}

	/**
	 * The COP of a circuit, with the defrost derating.
	 *
	 * @param circuit  the circuit
	 * @param outdoorC the outdoor temperature, in °C
	 * @param boost    whether boosted
	 * @return the COP
	 */
	public double cop(Circuit circuit, double outdoorC, boolean boost) {
		var defrost = outdoorC >= this.defrostFromC && outdoorC <= this.defrostToC ? this.defrostFactor : 1;
		return this.cop.cop(outdoorC, this.supplyC(circuit, outdoorC, boost)) * defrost;
	}

	/**
	 * The most heat the heat pump delivers.
	 *
	 * @param outdoorC the outdoor temperature, in °C
	 * @return the heat output, in W
	 */
	public double maxHeatW(double outdoorC) {
		return this.maxHeatW * Math.min(1.1, Math.max(0.6, 1 + this.heatPerK * (outdoorC - 7)));
	}

	/**
	 * Whether the boiler does all the heating in a slot: below the switch
	 * temperature, or with price control when gas heat is cheaper.
	 *
	 * @param outdoorC        the outdoor temperature, in °C
	 * @param buyEurPerKwh    the electricity price
	 * @param copNormal       the heat pump's COP
	 * @return true for a gas slot
	 */
	public boolean gasOnly(double outdoorC, double buyEurPerKwh, double copNormal) {
		if (this.hybrid == null) {
			return false;
		}
		if (this.hybrid.switchTemperatureC() != null && outdoorC < this.hybrid.switchTemperatureC()) {
			return true;
		}
		return this.hybrid.control() == Hybrid.Control.PRICE
				&& this.hybrid.heatEurPerKwh() < buyEurPerKwh / copNormal;
	}
}
