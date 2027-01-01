package io.openems.edge.controller.scheduling.dp;

import static org.osgi.service.component.annotations.ReferenceCardinality.MULTIPLE;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.scheduling.api.PlanableController;
import io.openems.edge.scheduling.planning.DpArbitration;
import io.openems.edge.scheduling.planning.GridRoom;
import io.openems.edge.scheduling.planning.PlanningException;
import io.openems.edge.timeofusetariff.api.TariffManager;
import io.openems.edge.timeofusetariff.api.TimeOfUsePrices;

/**
 * The DP (Dynamic Programming) Controller: the Allocator. Collects every
 * registered {@link PlanableController}, runs {@link DpArbitration}'s
 * Tier-1/Tier-2 water-filling loop once per 15-minute slot, and commits the
 * result by calling {@code executePlan} on each resource.
 *
 * <p>
 * <b>Known, deliberate simplifications:</b> {@code availableCapacityW} is a
 * flat {@code gridCapacityW - baseLoadW} every slot, and the export capacity
 * a flat {@code gridExportCapacityW + baseLoadW} (the base load absorbs
 * production too). Local production is not part of either: a producing
 * resource (PV) reports its own forecast and {@link DpArbitration} adds its
 * production to the consumers' capacity per slot. A balancing resource
 * (battery) gets the residual of the other plans and the flat base load.
 * Tier-2 ordering is plain
 * registration order, not the marginal-cost refinement logged as a post-MVP
 * item.
 *
 * <p>
 * Prices come from the {@link TariffManager}: the grid-buy and grid-sell
 * day-ahead prices. Sell prices fall back to the buy price per slot where none
 * is known. Each resource costs its energy by the change it makes to the
 * site's grid bill at those prices, given the rest of the site's latest plans
 * (see {@link DpArbitration}).
 */
@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Controller.Scheduling.Dp", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class ControllerSchedulingDpImpl extends AbstractOpenemsComponent implements Controller, OpenemsComponent {

	private static final long SLOT_DURATION_SECONDS = 900;
	private static final double MWH_PER_KWH = 1000.0;

	private final Logger log = LoggerFactory.getLogger(ControllerSchedulingDpImpl.class);

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = MULTIPLE)
	private volatile List<PlanableController> planableControllers;

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = OPTIONAL)
	private volatile TariffManager tariffManager = null;

	@Reference
	private ComponentManager componentManager;

	private Config config;
	private Instant lastPlannedSlotStart;

	public ControllerSchedulingDpImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values() //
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
	public void run() throws OpenemsNamedException {
		// Every cycle: the phase guard caps the resources before they run (this Controller runs
		// before them in the Scheduler).
		this.guardPhases();
		var now = Instant.now();
		var currentSlotStart = currentSlotStart(now);
		if (currentSlotStart.equals(this.lastPlannedSlotStart)) {
			// Already replanned for this slot; resources execute their own
			// committed plan slot-by-slot independently (see each
			// Controller's own run()) — the DP Controller only needs to
			// act once per slot, not every Cycle.
			return;
		}
		this.replan(now);
		this.lastPlannedSlotStart = currentSlotStart;
	}

	private static Instant currentSlotStart(Instant now) {
		var epochSeconds = now.getEpochSecond();
		return Instant.ofEpochSecond(epochSeconds - epochSeconds % SLOT_DURATION_SECONDS);
	}

	private void replan(Instant now) throws OpenemsNamedException {
		var resources = List.copyOf(this.planableControllers);
		if (resources.isEmpty()) {
			return;
		}

		var slotCount = this.config.planningHorizonSlots();
		var tariffManager = this.tariffManager;
		var priceEurPerKwh = pricesEurPerKwh(
				tariffManager == null ? TimeOfUsePrices.EMPTY_PRICES : tariffManager.getGridBuyDayAheadPrices(),
				flatPrice(slotCount, this.config.fallbackPriceEurPerKwh()));
		var sellPriceEurPerKwh = pricesEurPerKwh(
				tariffManager == null ? TimeOfUsePrices.EMPTY_PRICES : tariffManager.getGridSellDayAheadPrices(),
				priceEurPerKwh);
		var availableCapacityW = this.availableCapacity(priceEurPerKwh.length);
		var availableExportCapacityW = this.availableExportCapacity(priceEurPerKwh.length);

		var baseLoadW = new double[priceEurPerKwh.length];
		Arrays.fill(baseLoadW, this.config.baseLoadW());

		DpArbitration.Result result;
		try {
			result = DpArbitration.runDetailed(List.copyOf(resources), priceEurPerKwh, sellPriceEurPerKwh,
					availableCapacityW, availableExportCapacityW, baseLoadW, this.config.maxRounds(),
					this.config.convergenceThresholdFraction());
		} catch (PlanningException e) {
			throw new OpenemsException(e.getMessage());
		}
		if (this.config.logPlan()) {
			this.logInfo(this.log, PlanTable.format(currentSlotStart(now), ZoneId.systemDefault(), priceEurPerKwh,
					sellPriceEurPerKwh, this.config.baseLoadW(), result));
		}

		for (var resource : resources) {
			resource.executePlan(now);
		}
	}

	/**
	 * The prices for the planning horizon in Euro/kWh, one per slot of the
	 * fallback: where the tariff has none (no tariff, a gap, or beyond its last
	 * price), the fallback's price for that slot.
	 *
	 * @param prices   the tariff's prices, in Euro/MWh
	 * @param fallback the prices to fall back to, in Euro/kWh; its length is the
	 *                 planning horizon
	 * @return the prices in Euro/kWh
	 */
	static double[] pricesEurPerKwh(TimeOfUsePrices prices, double[] fallback) {
		var pricesEurPerMwh = prices.asArray();
		var out = new double[fallback.length];
		for (var i = 0; i < out.length; i++) {
			var priceEurPerMwh = i < pricesEurPerMwh.length ? pricesEurPerMwh[i] : null;
			out[i] = priceEurPerMwh == null ? fallback[i] : priceEurPerMwh / MWH_PER_KWH;
		}
		return out;
	}

	private static double[] flatPrice(int slotCount, double priceEurPerKwh) {
		var out = new double[slotCount];
		Arrays.fill(out, priceEurPerKwh);
		return out;
	}

	// The room per slot from GridRoom, shared with the simulator (2027-01-01): per phase for the
	// resources that tell their phases; the base load is still flat and spread evenly.
	private GridRoom room() {
		var shares = this.planableControllers.stream().map(PlanableController::phaseShares)
				.filter(s -> s != null).toArray(double[][]::new);
		return new GridRoom(this.config.gridCapacityW(), this.config.gridExportCapacityW(),
				this.config.phaseGuard() ? shares : null);
	}

	/**
	 * The central phase guard (2027-01-01), the same as the simulator's per
	 * quarter: from the grid meter per phase, each resource that can be capped
	 * gets the room left on its phases, the battery last.
	 */
	private void guardPhases() {
		var capped = this.planableControllers.stream().filter(r -> r.phaseShares() != null).toList();
		if (capped.isEmpty()) {
			return;
		}
		var caps = this.config.phaseGuard() ? PhaseCaps.compute(this.room(), this.gridPhaseW(), capped.stream()
				.map(r -> new PhaseCaps.Entry(r.phaseShares(), r.currentPowerW(), r.balancesResidual())).toList())
				: null;
		for (var i = 0; i < capped.size(); i++) {
			capped.get(i).setPowerCapW(caps == null ? Double.MAX_VALUE : caps[i]);
		}
	}

	/** The grid meter's power per phase, import positive, or null when not measured per phase. */
	private double[] gridPhaseW() {
		try {
			ElectricityMeter meter = this.componentManager.getComponent(this.config.meter_id());
			var l1 = meter.getActivePowerL1().get();
			var l2 = meter.getActivePowerL2().get();
			var l3 = meter.getActivePowerL3().get();
			return l1 == null || l2 == null || l3 == null ? null : new double[] { l1, l2, l3 };
		} catch (OpenemsNamedException | ClassCastException e) {
			return null;
		}
	}

	private double[] availableCapacity(int slotCount) {
		var room = this.room();
		var out = new double[slotCount];
		for (var i = 0; i < slotCount; i++) {
			out[i] = room.importRoomW(this.config.baseLoadW(), 0, null, null);
		}
		return out;
	}

	private double[] availableExportCapacity(int slotCount) {
		var room = this.room();
		var out = new double[slotCount];
		for (var i = 0; i < slotCount; i++) {
			out[i] = room.exportRoomW(this.config.baseLoadW());
		}
		return out;
	}
}
