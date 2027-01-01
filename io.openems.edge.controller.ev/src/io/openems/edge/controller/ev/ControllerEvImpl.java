package io.openems.edge.controller.ev;

import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.referencetarget.GenerateTargetsFromReferences;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.evcharger.api.EvCharger;
import io.openems.edge.evcharger.api.EvChargerStatus;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.scheduling.algorithm.ExecutionPlan;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.api.PlanableController;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanningException;
import io.openems.edge.scheduling.planning.ev.EvMode;
import io.openems.edge.scheduling.planning.ev.EvPhysics;
import io.openems.edge.scheduling.planning.ev.EvPhysicsConfig;
import io.openems.edge.scheduling.planning.ev.EvPlanning;

/**
 * The general EV-Charging Controller (spec, 2027-01-01). It plans the car's
 * charging like the other Plan-able resources (OFF / ON / BOOST, FORCED before
 * the departure), and each cycle sets the charger's current: the mode's
 * current under the central phase guard's cap in every mode, a pause below
 * the minimum current ({@link EvExecution}, the same rule as the simulator).
 * It knows no charger brand: it writes the {@link EvCharger} Channels, and a
 * device such as EvCharger.Mqtt with a driver (bridge-zaptec) does the rest.
 */
@Designate(ocd = Config.class, factory = true)
@GenerateTargetsFromReferences("evcharger")
@Component(//
		name = "Controller.Ev", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class ControllerEvImpl extends AbstractOpenemsComponent
		implements ControllerEv, PlanableController, Controller, OpenemsComponent {

	private static final long SLOT_SECONDS = (long) EvPhysics.SLOT_DURATION_SECONDS;
	// A charger that allows a current change only now and then (Zaptec: 900 s).
	private static final int SLOW_CHARGER_SECONDS = 60;

	@Reference
	private ComponentManager componentManager;

	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY, //
			target = "(&(id=${config.evcharger_id})(enabled=true))")
	private EvCharger evcharger;

	private Config config;
	private EvPhysicsConfig physics;
	private LocalTime departureTime;
	private EvExecution execution;
	private final EvSessionTracker session = new EvSessionTracker();

	private EvMode priorMode = EvMode.OFF;
	private ExecutionPlan<EvMode> pendingPlan;
	private OptionalInt pendingSlack = OptionalInt.empty();
	private ExecutionPlan<EvMode> activePlan;
	private Instant activePlanStart;
	private OptionalInt slack = OptionalInt.empty();

	// The central phase guard's cap (W), set every cycle before run().
	private volatile double powerCapW = Double.MAX_VALUE;

	public ControllerEvImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values(), //
				ControllerEv.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.config = config;
		this.physics = new EvPhysicsConfig(config.capacityKwh() * 1000, phaseCount(config.phases()),
				config.minCurrentA(), config.maxCurrentA(), 230, config.chargeEfficiency(),
				config.chargeLimitSoc() / 100.0, config.taperSoc() / 100.0);
		this.departureTime = LocalTime.parse(config.departureTime());
		this.execution = new EvExecution(this.physics, Duration.ofSeconds(config.resumeDelaySeconds()));
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	private Instant now() {
		return Instant.now(this.componentManager.getClock());
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) throws PlanningException {
		var now = this.now();
		this.session.update(now, this.plugged(), this.departureTime, ZoneId.systemDefault());
		var soc = this.soc();
		if (!this.session.active() || this.config.mode() != ManualMode.AUTO) {
			// No car, or a fixed mode: nothing to plan; the DP sees no load.
			this.pendingPlan = null;
			this.pendingSlack = OptionalInt.empty();
			var n = slots.size();
			var modes = new String[n];
			Arrays.fill(modes, EvMode.OFF.name());
			var socs = new double[n];
			Arrays.fill(socs, soc);
			return new PlanSummary(new double[n], new double[n], modes, socs);
		}
		var settings = new EvPlanning.Settings(this.physics, this.config.deadlineMissedCostEurPerKwh(),
				this.config.extraChargeValueFactor(), this.config.minSlotsInMode(), this.config.startCostEur());
		var target = new EvPlanning.Session(this.session.departureSlot(now, SLOT_SECONDS),
				this.config.targetSoc() / 100.0);
		var result = EvPlanning.plan(slots, settings, soc, target, this.priorMode, 0);
		this.pendingPlan = result.plan();
		this.pendingSlack = result.slack();
		return result.summary();
	}

	@Override
	public void executePlan(Instant planStart) {
		this.activePlan = this.pendingPlan;
		this.activePlanStart = planStart;
		this.slack = this.pendingSlack;
	}

	@Override
	public OptionalInt slackSlots() {
		return this.slack;
	}

	@Override
	public double[] phaseShares() {
		return sharesOf(this.config.phases());
	}

	@Override
	public double currentPowerW() {
		if (this.evcharger instanceof ElectricityMeter meter) {
			var p = meter.getActivePower().get();
			if (p != null) {
				return p;
			}
		}
		// No state: count it at its set current, on the safe side.
		var ma = this.evcharger.getSetCurrentChannel().value().get();
		return ma == null ? Double.NaN : ma / 1000.0 * this.physics.phases() * this.physics.voltageV();
	}

	@Override
	public void setPowerCapW(double maxW) {
		this.powerCapW = maxW;
	}

	@Override
	public void run() throws OpenemsNamedException {
		var now = this.now();
		var plugged = this.plugged();
		this.session.update(now, plugged, this.departureTime, ZoneId.systemDefault());
		this.channel(ControllerEv.ChannelId.CHARGER_UNKNOWN)
				.setNextValue(this.evcharger.getStatus() == EvChargerStatus.UNDEFINED);
		this.channel(ControllerEv.ChannelId.ESTIMATED_SOC).setNextValue((int) Math.round(this.soc() * 100));

		var mode = EvMode.OFF;
		var budgetW = 0.0;
		switch (this.config.mode()) {
		case OFF -> mode = EvMode.OFF;
		case ON -> {
			mode = EvMode.ON;
			budgetW = this.physics.maxPowerW();
		}
		case BOOST -> mode = EvMode.BOOST;
		case AUTO -> {
			var slot = this.activePlan == null ? -1
					: (int) Math.floorDiv(Duration.between(this.activePlanStart, now).getSeconds(), SLOT_SECONDS);
			if (slot >= 0 && slot < this.activePlan.slots().size()) {
				var planned = this.activePlan.slots().get(slot);
				mode = planned.mode();
				budgetW = planned.energyUsedWh() / (SLOT_SECONDS / 3600.0);
			}
		}
		}
		if (!plugged) {
			mode = EvMode.OFF;
		}
		this.priorMode = mode;
		this.channel(ControllerEv.ChannelId.PLANNED_MODE).setNextValue(mode.name());

		var interval = this.evcharger.getMinCurrentIntervalChannel().value().get();
		var slow = interval != null && interval > SLOW_CHARGER_SECONDS;
		var command = this.execution.next(now, SLOT_SECONDS, mode, budgetW, this.powerCapW, slow);
		this.channel(ControllerEv.ChannelId.PAUSED_BY_GUARD).setNextValue(command.paused());
		this.channel(ControllerEv.ChannelId.CHARGE_CURRENT)
				.setNextValue(command.charging() ? command.currentA() : 0.0);
		if (!plugged && this.evcharger.getStatus() == EvChargerStatus.UNDEFINED) {
			return;
		}
		this.evcharger.getChargingEnabledChannel().setNextWriteValue(command.charging());
		this.evcharger.getSetCurrentChannel().setNextWriteValue((int) Math.round(command.currentA() * 1000));
		this.evcharger.getPhasesChannel().setNextWriteValue(this.physics.phases());
	}

	private boolean plugged() {
		return this.evcharger.getStatus().plugged();
	}

	private double soc() {
		return EvSessionTracker.soc(this.evcharger.getCarSocChannel().value().get(),
				this.evcharger.getSessionEnergyChannel().value().get(), this.config.socAtArrival() / 100.0,
				this.physics.capacityWh(), this.physics.chargeEfficiency(), this.physics.chargeLimitSoc());
	}

	static int phaseCount(String phases) {
		return sharesOf(phases)[0] > 0 && sharesOf(phases)[1] > 0 ? 3 : 1;
	}

	/**
	 * The share per phase of a phase list such as "L1L2L3" or "L2".
	 *
	 * @param phases the list
	 * @return the shares
	 */
	static double[] sharesOf(String phases) {
		var on = new boolean[3];
		var n = 0;
		for (var p = 0; p < 3; p++) {
			on[p] = phases != null && phases.contains("L" + (p + 1));
			n += on[p] ? 1 : 0;
		}
		var shares = new double[3];
		for (var p = 0; p < 3; p++) {
			shares[p] = n == 0 ? 1.0 / 3 : on[p] ? 1.0 / n : 0;
		}
		return shares;
	}
}
