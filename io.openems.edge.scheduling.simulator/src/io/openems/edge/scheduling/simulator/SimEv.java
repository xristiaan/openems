package io.openems.edge.scheduling.simulator;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanableResource;
import io.openems.edge.scheduling.planning.ev.EvMode;
import io.openems.edge.scheduling.planning.ev.EvPhysics;
import io.openems.edge.scheduling.planning.ev.EvPlanning;

/**
 * The simulated car on its charger. While a session is on (plugged in), it
 * plans with {@link EvPlanning} exactly like the EV-Charging Controller and
 * executes the planned slot; between sessions it has no plan. A "dumb"
 * instance charges at full power from plug-in until the session's target,
 * as an uncontrolled charger does: the references.
 */
final class SimEv implements PlanableResource {

	static final String ID = "ev";

	private final Scenario.Ev ev;
	private final boolean dumb;
	private Scenario.EvSession session;
	private Instant now;
	private double soc = Double.NaN;
	private EvMode priorMode = EvMode.OFF;
	private int lockRemaining;
	private EvPlanning.Result lastPlan;
	private double chargedKwh;
	private double shortfallKwh;

	private final double slotHours;

	SimEv(Scenario.Ev ev, boolean dumb, double slotHours) {
		this.ev = ev;
		this.dumb = dumb;
		this.slotHours = slotHours;
	}

	@Override
	public String id() {
		return ID;
	}

	/**
	 * Moves to the next quarter: a car arrives (SoC at arrival) or leaves
	 * (the shortfall to its target is counted).
	 *
	 * @param start the start of the quarter
	 */
	void update(Instant start) {
		this.now = start;
		final var before = this.session;
		if (this.session != null && !start.isBefore(this.session.depart())) {
			this.shortfallKwh += Math.max(0, this.session.targetSoc() - this.soc)
					* this.ev.settings().physics().capacityWh() / 1000;
			this.session = null;
			this.soc = Double.NaN;
		}
		if (this.session == null) {
			for (var s : this.ev.sessions()) {
				if (!start.isBefore(s.arrive()) && start.isBefore(s.depart())) {
					this.session = s;
					this.soc = s.socAtArrival();
					this.priorMode = EvMode.OFF;
					this.lockRemaining = 0;
					break;
				}
			}
		}
		if (this.session != before) {
			this.lastPlan = null;
			this.sessionChanged = true;
		}
	}

	private boolean sessionChanged;

	/**
	 * Whether a car arrived or left since the last plan, so planning only
	 * once a day must plan again.
	 *
	 * @return true if so
	 */
	boolean sessionChanged() {
		return this.sessionChanged;
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) {
		this.sessionChanged = false;
		if (this.session == null) {
			return new PlanSummary(new double[slots.size()], new double[slots.size()]);
		}
		this.lastPlan = EvPlanning.plan(slots, this.ev.settings(), this.soc,
				new EvPlanning.Session(this.departureSlot(), this.session.targetSoc()), this.priorMode,
				this.lockRemaining);
		return this.lastPlan.summary();
	}

	private int departureSlot() {
		var seconds = Duration.between(this.now, this.session.depart()).getSeconds();
		return (int) Math.ceil(seconds / (this.slotHours * 3600));
	}

	@Override
	public void executePlan(Instant planStart) {
		// The simulation executes slot 0 itself, see execute().
	}

	@Override
	public OptionalInt slackSlots() {
		return this.lastPlan == null ? OptionalInt.empty() : this.lastPlan.slack();
	}

	/**
	 * Executes this quarter: the planned slot, or for a dumb charger full
	 * power until the target.
	 *
	 * @param slot the slot's index in the last plan
	 * @return what happened
	 */
	Executed execute(int slot) {
		return this.execute(slot, Double.MAX_VALUE);
	}

	/**
	 * Executes this quarter with at most this power (a load manager keeping the
	 * phases below the main fuse).
	 *
	 * @param slot the slot's index in the last plan
	 * @param maxW the most it may draw, in W
	 * @return what happened
	 */
	Executed execute(int slot, double maxW) {
		if (this.session == null) {
			return new Executed(null, 0, Double.NaN);
		}
		var physics = new EvPhysics(this.ev.settings().physics(), 1, this.slotHours * 3600);
		EvMode mode;
		double budgetW;
		if (this.dumb) {
			mode = EvMode.FORCED;
			budgetW = Double.MAX_VALUE;
		} else if (this.lastPlan == null) {
			mode = EvMode.OFF;
			budgetW = 0;
		} else {
			var planned = this.lastPlan.plan().slots().get(slot);
			mode = planned.mode();
			budgetW = planned.energyUsedWh() / this.slotHours;
		}
		// The guard's cap in every mode (EvCurrent, shared with the controller).
		var result = physics.apply(this.soc, mode, 0, budgetW, this.session.targetSoc(), maxW);
		this.soc = result.nextState();
		if (mode != this.priorMode) {
			this.lockRemaining = Math.max(0, this.ev.settings().minSlotsInMode() - 1);
		} else {
			this.lockRemaining = Math.max(0, this.lockRemaining - 1);
		}
		this.priorMode = mode;
		var powerW = result.energyUsedWh() / this.slotHours;
		this.chargedKwh += result.energyUsedWh() / 1000;
		return new Executed(mode, powerW, this.soc);
	}

	double chargedKwh() {
		return this.chargedKwh;
	}

	/**
	 * The energy short of the targets so far, in kWh (in the battery),
	 * including a session still going on at the end.
	 *
	 * @return the shortfall
	 */
	double shortfallKwh() {
		var open = this.session == null ? 0
				: Math.max(0, this.session.targetSoc() - this.soc) * this.ev.settings().physics().capacityWh() / 1000;
		return this.shortfallKwh + open;
	}

	/**
	 * One executed quarter.
	 *
	 * @param mode   the mode, or null without a car
	 * @param powerW the charging power from the grid side, in W
	 * @param soc    the car's SoC at the end, or NaN without a car
	 */
	record Executed(EvMode mode, double powerW, double soc) {
	}
}
