package io.openems.edge.controller.ess.battery;

import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.referencetarget.GenerateTargetsFromReferences;
import io.openems.edge.common.channel.IntegerReadChannel;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.sum.Sum;
import io.openems.edge.common.type.Phase.SingleOrAllPhase;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.ess.api.PowerConstraint;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;
import io.openems.edge.scheduling.algorithm.ExecutionPlan;
import io.openems.edge.scheduling.algorithm.TimeSlot;
import io.openems.edge.scheduling.api.PlanableController;
import io.openems.edge.scheduling.planning.PlanSummary;
import io.openems.edge.scheduling.planning.PlanningException;
import io.openems.edge.scheduling.planning.battery.BatteryMode;
import io.openems.edge.scheduling.planning.battery.BatteryPhysics;
import io.openems.edge.scheduling.planning.battery.BatteryPhysicsConfig;
import io.openems.edge.scheduling.planning.battery.BatteryPlanning;
import io.openems.edge.scheduling.planning.battery.PeakReserve;

/**
 * The Battery Controller: a Plan-able Controller for a battery ESS,
 * implementing {@link PlanableController} so the DP Controller can call it
 * uniformly alongside any other resource type. Day-ahead planning
 * ({@link #createPlan}) and real-time execution
 * ({@link #executePlan}/{@link #run}) are split exactly as the Plan-able
 * Controller interface specifies — the actual physics live in
 * {@link BatteryPhysics}, a plain Java class with no OpenEMS dependency at
 * all, per the project's "keep every algorithm OpenEMS-free" principle.
 */
@Designate(ocd = Config.class, factory = true)
@GenerateTargetsFromReferences("ess")
@Component(//
		name = "Controller.Ess.Battery", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class ControllerEssBatteryImpl extends AbstractOpenemsComponent
		implements ControllerEssBattery, PlanableController, Controller, OpenemsComponent {

	@Reference
	private ConfigurationAdmin cm;

	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY, //
			target = "(&(id=${config.ess_id})(enabled=true))")
	private ManagedSymmetricEss ess;

	@Reference
	private Sum sum;

	private Config config;

	// Forward-walk mode-lock state, carried from one plan/slot to the next.
	private BatteryMode priorMode = BatteryMode.OFF;
	private int lockRemaining = 0;

	// Computed by createPlan, not yet committed.
	private ExecutionPlan<BatteryMode> pendingPlan;

	// The central phase guard's cap on charging (W), set every cycle before run().
	private volatile double powerCapW = Double.MAX_VALUE;
	// The central phase guard's discharge demand for a phase above its fuse (W).
	private volatile double peakDemandW = 0;

	// Committed by executePlan; what run()/executeSlot actually acts on.
	private ExecutionPlan<BatteryMode> activePlan;
	private Instant activePlanStart;

	public ControllerEssBatteryImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values(), //
				ControllerEssBattery.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.config = config;
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public PlanSummary createPlan(List<TimeSlot> slots) throws PlanningException {
		try {
			return this.createPlanFromState(slots);
		} catch (OpenemsNamedException e) {
			throw new PlanningException(e);
		}
	}

	private PlanSummary createPlanFromState(List<TimeSlot> slots) throws OpenemsNamedException {
		var settings = new BatteryPlanning.Settings(this.physicsConfig(), this.config.deviationCostEurPerKwhH(),
				this.config.endOfHorizonValueFactor());
		var currentSoc = this.ess.getSoc().getOrError() / 100.0;
		var result = BatteryPlanning.plan(slots, settings, currentSoc, this.setpointSoc(), this.priorMode,
				this.lockRemaining);
		this.pendingPlan = result.plan();
		return result.summary();
	}

	@Override
	public void executePlan(Instant planStart) {
		this.activePlan = this.pendingPlan;
		this.activePlanStart = planStart;
	}

	@Override
	public OptionalInt slackSlots() {
		// Battery is a comfort-band resource (stay within a SoC range), not a
		// deadline resource — it has nothing forcing it to a specific value
		// by a specific time, so it's never Tier-1-urgent.
		return OptionalInt.empty();
	}

	@Override
	public boolean balancesResidual() {
		// The battery picks up the plan's slack: it absorbs surplus and
		// provides shortfall, in the direction of its budget.
		return true;
	}

	@Override
	public void run() throws OpenemsNamedException {
		this.executeSlot(Instant.now());
	}

	@Override
	public double[] phaseShares() {
		return sharesOf(this.config.phases());
	}

	@Override
	public double currentPowerW() {
		// OpenEMS's ESS convention is discharge-positive; charging counts positive here.
		var p = this.ess.getActivePower().get();
		return p == null ? Double.NaN : -p;
	}

	@Override
	public void setPowerCapW(double maxW) {
		this.powerCapW = maxW;
	}

	@Override
	public void setPeakDemandW(double demandW) {
		this.peakDemandW = demandW;
	}

	@Override
	public double peakSupportW() {
		var soc = this.ess.getSoc().get();
		if (soc == null) {
			return 0;
		}
		try {
			// what the reserve holds for a quarter at full power
			return this.reserve().maxShaveW(this.fullPhysicsConfig(), soc / 100.0, 0.25);
		} catch (OpenemsNamedException e) {
			return 0;
		}
	}

	private PeakReserve reserve() {
		return new PeakReserve(this.config.peakReserveKwh());
	}

	/**
	 * The ESS power with the peak reserve (PeakReserve, the same as the
	 * simulator): with a discharge demand at least that (from the reserve, down
	 * to the normal band's original bottom); otherwise, below the raised
	 * bottom, at least the refill (the cap on charging follows after).
	 *
	 * @param essPowerW the ESS power, discharge-positive
	 * @param reserve   the reserve
	 * @param full      the physics without the reserve
	 * @param soc       the state of charge, 0-1, or null
	 * @param demandW   the guard's discharge demand, in W
	 * @return the ESS power, discharge-positive
	 */
	static int withReserve(int essPowerW, PeakReserve reserve, BatteryPhysicsConfig full, Double soc, double demandW) {
		if (!reserve.active() || soc == null) {
			return essPowerW;
		}
		if (demandW > 0) {
			// a minute ahead: as long as there is energy above the bottom, at full power
			var shave = Math.min(demandW, reserve.maxShaveW(full, soc, 1.0 / 60));
			return Math.max(essPowerW, (int) Math.ceil(shave));
		}
		var refill = reserve.refillW(full, soc, BatteryPhysics.SLOT_DURATION_SECONDS / 3600.0);
		return essPowerW > 0 || refill <= 0 ? essPowerW : Math.min(essPowerW, -(int) Math.floor(refill));
	}

	/**
	 * The shares of L1, L2, L3 of a phase list such as "L1L2L3" or "L2"; evenly
	 * when it names none.
	 *
	 * @param phases the phases
	 * @return the shares, adding up to 1
	 */
	static double[] sharesOf(String phases) {
		var on = new boolean[] { phases != null && phases.contains("L1"), phases != null && phases.contains("L2"),
				phases != null && phases.contains("L3") };
		var n = (on[0] ? 1 : 0) + (on[1] ? 1 : 0) + (on[2] ? 1 : 0);
		var out = new double[3];
		for (var p = 0; p < 3; p++) {
			out[p] = n == 0 ? 1.0 / 3 : on[p] ? 1.0 / n : 0;
		}
		return out;
	}

	/**
	 * The ESS power with the phase guard's cap on charging.
	 *
	 * @param essPowerW the ESS power, discharge-positive
	 * @param capW      the most it may charge, in W
	 * @return the ESS power, discharge-positive
	 */
	static int capCharge(int essPowerW, double capW) {
		return -essPowerW > capW ? -(int) Math.floor(Math.max(0, capW)) : essPowerW;
	}

	/**
	 * Execute Slot: commands the Ess for whichever slot of the active plan
	 * {@code now} falls into, or holds no constraint if there is none.
	 *
	 * @param now the current time
	 * @throws OpenemsNamedException if applying the power constraint fails
	 */
	void executeSlot(Instant now) throws OpenemsNamedException {
		var slotIndex = this.activePlan == null ? -1 : this.slotIndexFor(now);
		if (slotIndex < 0 || slotIndex >= this.activePlan.slots().size()) {
			this.channel(ControllerEssBattery.ChannelId.NO_PLAN_AVAILABLE).setNextValue(true);
			this.activePlan = null;
			return;
		}
		this.channel(ControllerEssBattery.ChannelId.NO_PLAN_AVAILABLE).setNextValue(false);

		var plannedSlot = this.activePlan.slots().get(slotIndex);
		this.priorMode = plannedSlot.mode();
		this.channel(ControllerEssBattery.ChannelId.PLANNED_MODE).setNextValue(plannedSlot.mode().name());

		var socNow = this.ess.getSoc().get();
		var essPowerW = capCharge(withReserve(this.essPowerW(plannedSlot.mode(), plannedSlot.energyUsedWh()),
				this.reserve(), this.fullPhysicsConfig(), socNow == null ? null : socNow / 100.0, this.peakDemandW),
				this.powerCapW);
		this.channel(ControllerEssBattery.ChannelId.PLANNED_POWER).setNextValue(essPowerW);

		PowerConstraint.apply(this.ess, this.id(), SingleOrAllPhase.ALL, Pwr.ACTIVE, Relationship.EQUALS, essPowerW);
	}

	/**
	 * The ESS power to command this cycle, discharge-positive. OFF: idle.
	 * With a set-point: the slot's planned energy spread evenly over the slot
	 * (the physics stops at the set-point, so this reaches the same
	 * end-of-slot SoC). Otherwise the battery picks up the measured slack in
	 * real time — the actual surplus or shortfall, not the planned one —
	 * within the mode's C-rate and SoC band.
	 *
	 * @param mode            the planned mode
	 * @param plannedEnergyWh the slot's planned energy, charge-positive
	 * @return the ESS power in W
	 * @throws OpenemsNamedException if the ESS capacity is not available
	 */
	private int essPowerW(BatteryMode mode, double plannedEnergyWh) throws OpenemsNamedException {
		if (mode == BatteryMode.OFF) {
			return 0;
		}
		// This Controller's own convention is charge-positive; OpenEMS's ESS
		// convention is discharge-positive — flip the sign when commanding.
		var slotHours = BatteryPhysics.SLOT_DURATION_SECONDS / 3600.0;
		var plannedEssPowerW = (int) Math.round(-plannedEnergyWh / slotHours);

		var essActivePower = this.ess.getActivePower().get();
		var gridActivePower = this.sum.getGridActivePower().get();
		var soc = this.ess.getSoc().get();
		var forced = mode == BatteryMode.GRID_CHARGE || mode == BatteryMode.GRID_DISCHARGE;
		if (forced || this.setpointSoc() != null || essActivePower == null || gridActivePower == null
				|| soc == null) {
			return plannedEssPowerW;
		}
		var physics = new BatteryPhysics(this.physicsConfig());
		return BatteryPhysics.followResidualW(essActivePower, gridActivePower,
				physics.maxChargeW(mode, soc / 100.0), physics.maxDischargeW(mode, soc / 100.0));
	}

	private int slotIndexFor(Instant now) {
		var elapsedSeconds = Duration.between(this.activePlanStart, now).getSeconds();
		return (int) Math.floorDiv(elapsedSeconds, (long) BatteryPhysics.SLOT_DURATION_SECONDS);
	}

	// The physics the planning and the normal steering use: the normal band raised by the peak reserve.
	private BatteryPhysicsConfig physicsConfig() throws OpenemsNamedException {
		return this.reserve().planned(this.fullPhysicsConfig());
	}

	private BatteryPhysicsConfig fullPhysicsConfig() throws OpenemsNamedException {
		var capacityWh = (double) this.ess.getCapacity().getOrError();
		return new BatteryPhysicsConfig(//
				capacityWh, //
				this.config.socMinNormal(), this.config.socMaxNormal(), //
				this.config.socMinSafe(), this.config.socMaxSafe(), //
				this.config.cRateOnCharge(), this.config.cRateOnDischarge(), //
				this.config.cRateBoostCharge(), this.config.cRateBoostDischarge(), //
				this.config.cRateForcedCharge(), this.config.cRateForcedDischarge(), //
				this.config.cRateForcedBoostCharge(), this.config.cRateForcedBoostDischarge(), //
				this.config.chargeEfficiency(), this.config.dischargeEfficiency(), //
				this.config.degradationCostEurPerKwh(), this.config.degradationCostBoostMultiplier(), //
				this.config.gridCharging(), this.config.gridDischarge());
	}

	/**
	 * The optional external set-point, from {@link ControllerEssBattery.ChannelId#SETPOINT_SOC}.
	 *
	 * @return the set-point as a SoC fraction (0-1), or null if none is set
	 */
	private Double setpointSoc() {
		IntegerReadChannel channel = this.channel(ControllerEssBattery.ChannelId.SETPOINT_SOC);
		var percent = channel.value();
		return percent.isDefined() ? Math.max(0, Math.min(100, percent.get())) / 100.0 : null;
	}
}
