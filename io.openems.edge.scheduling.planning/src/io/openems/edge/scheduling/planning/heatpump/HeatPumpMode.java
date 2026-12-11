package io.openems.edge.scheduling.planning.heatpump;

/** The heat pump's Operation Modes: the SG-Ready states. */
public enum HeatPumpMode {
	/** SG 1: compressor off; the children cool down. */
	BLOCKED,
	/** SG 2: the heat pump follows its own control. */
	NORMAL,
	/** SG 3: heating curve and tap water set point raised by the boost offset. */
	BOOST,
	/** SG 4: ordered on, the highest set points. */
	FORCED;
}
