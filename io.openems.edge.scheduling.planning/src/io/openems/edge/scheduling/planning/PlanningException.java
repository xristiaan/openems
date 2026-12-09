package io.openems.edge.scheduling.planning;

/**
 * A resource could not make a plan, typically because its current state
 * (state of charge, room temperature) is not available. Plain Java, so the
 * planning stays free of OpenEMS; an OpenEMS controller wraps the cause.
 */
public class PlanningException extends Exception {

	private static final long serialVersionUID = 1L;

	public PlanningException(String message) {
		super(message);
	}

	public PlanningException(Throwable cause) {
		super(cause.getMessage(), cause);
	}
}
