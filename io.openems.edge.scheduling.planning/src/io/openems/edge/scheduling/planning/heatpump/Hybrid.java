package io.openems.edge.scheduling.planning.heatpump;

/**
 * The gas boiler of a hybrid heat pump (one device: the heat pump and the
 * boiler close-coupled).
 *
 * @param boilerHeatW         the boiler's heat output, in W
 * @param boilerEfficiency    heat per kWh of gas (upper heating value)
 * @param gasEurPerKwh        the gas price per kWh of gas
 * @param control             how the heat is split
 * @param switchTemperatureC  below this outdoor temperature the boiler does
 *                                all the heating; null for none
 */
public record Hybrid(double boilerHeatW, double boilerEfficiency, double gasEurPerKwh, Control control,
		Double switchTemperatureC) {

	/** How a hybrid splits the heat between the heat pump and the boiler. */
	public enum Control {
		/** The boiler takes over what the heat pump can't deliver. */
		CAPACITY,
		/** Also whenever gas heat is cheaper than heat-pump heat. */
		PRICE;
	}

	/**
	 * The price of a kWh of heat from the boiler.
	 *
	 * @return € per kWh of heat
	 */
	public double heatEurPerKwh() {
		return this.gasEurPerKwh / this.boilerEfficiency;
	}
}
