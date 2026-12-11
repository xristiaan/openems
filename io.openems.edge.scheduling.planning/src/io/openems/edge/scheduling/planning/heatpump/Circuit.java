package io.openems.edge.scheduling.planning.heatpump;

/**
 * The circuit a child of the heat pump is on. Each has its own supply
 * temperature, so its own COP; a heat pump serves one at a time (a three-way
 * valve), tap water first.
 */
public enum Circuit {
	/** Space heating: the heating curve's supply temperature. */
	SPACE_HEATING,
	/** Tap water: the tap water buffer's set point plus a margin. */
	TAP_WATER;
}
