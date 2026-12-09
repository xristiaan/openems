package io.openems.edge.scheduling.api;

import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.scheduling.planning.PlanableResource;

/**
 * A Plan-able resource that runs as an OpenEMS Controller on the Pi. The
 * contract itself ({@link PlanableResource}) is plain Java, so the same
 * planning runs in the command-line simulator.
 */
public interface PlanableController extends PlanableResource, OpenemsComponent {
}
