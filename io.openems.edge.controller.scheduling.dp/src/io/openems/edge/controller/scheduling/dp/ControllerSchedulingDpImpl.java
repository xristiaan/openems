package io.openems.edge.controller.scheduling.dp;

import static org.osgi.service.component.annotations.ReferenceCardinality.MULTIPLE;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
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
import io.openems.common.timedata.Resolution;
import io.openems.common.types.ChannelAddress;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.scheduling.api.PhaseRoomProvider;
import io.openems.edge.scheduling.api.PlanableController;
import io.openems.edge.scheduling.planning.advice.PhaseRoom;
import io.openems.edge.scheduling.planning.DpArbitration;
import io.openems.edge.scheduling.planning.GridRoom;
import io.openems.edge.scheduling.planning.PlanningException;
import io.openems.edge.timedata.api.Timedata;
import io.openems.edge.timeofusetariff.api.TariffManager;
import io.openems.edge.timeofusetariff.api.TimeOfUsePrices;

/**
 * The DP (Dynamic Programming) Controller: the Allocator. Collects every
 * registered {@link PlanableController}, runs {@link DpArbitration}'s
 * Tier-1/Tier-2 water-filling loop once per 15-minute slot, and commits the
 * result by calling {@code executePlan} on each resource.
 *
 * <p>
 * <b>Known, deliberate simplifications:</b> {@code availableCapacityW} is
 * {@code gridCapacityW} minus the base load forecast per slot, per phase when
 * the resources tell their phases ({@link GridRoom}, the same as the
 * simulator), and the export capacity {@code gridExportCapacityW} plus it (the
 * base load absorbs production too). The forecast is the measured
 * consumption of the same quarter on the previous days, which also holds the
 * planned consumers: on the safe side. Local production is not part of either: a producing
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
public class ControllerSchedulingDpImpl extends AbstractOpenemsComponent
		implements PhaseRoomProvider, Controller, OpenemsComponent {

	private static final long SLOT_DURATION_SECONDS = 900;
	private static final double MWH_PER_KWH = 1000.0;

	private final Logger log = LoggerFactory.getLogger(ControllerSchedulingDpImpl.class);

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = MULTIPLE)
	private volatile List<PlanableController> planableControllers;

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = OPTIONAL)
	private volatile TariffManager tariffManager = null;

	@Reference
	private ComponentManager componentManager;

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = OPTIONAL)
	private volatile Timedata timedata = null;

	// The room per phase of the last cycle (Switch-on Advice), null when unknown.
	private volatile PhaseRoom phaseRoom;

	// The measured consumption per slot, refreshed from Timedata once an hour.
	private ConsumptionHistory history = null;
	private Instant historyAt = Instant.EPOCH;

	private Config config;
	private Instant lastPlannedSlotStart;

	public ControllerSchedulingDpImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values(), //
				PhaseRoomProvider.ChannelId.values() //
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
		// The base load forecast per slot and phase (LoadForecast, the same as the simulator).
		var base = this.baseLoadForecast(now, priceEurPerKwh.length);
		var baseLoadW = new double[base.length];
		var room = this.room();
		var availableCapacityW = new double[base.length];
		var availableExportCapacityW = new double[base.length];
		for (var i = 0; i < base.length; i++) {
			baseLoadW[i] = base[i][0];
			availableCapacityW[i] = room.importRoomW(baseLoadW[i], 0,
					new double[] { base[i][1], base[i][2], base[i][3] }, null);
			availableExportCapacityW[i] = room.exportRoomW(baseLoadW[i]);
		}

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
					sellPriceEurPerKwh, Arrays.stream(baseLoadW).average().orElse(0), result));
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
		var gridPhaseW = this.gridPhaseW();
		this.updatePhaseRoom(capped, gridPhaseW);
		if (capped.isEmpty()) {
			return;
		}
		var result = this.config.phaseGuard() ? PhaseCaps.computeAll(this.room(), gridPhaseW, capped.stream()
				.map(r -> new PhaseCaps.Entry(r.phaseShares(), r.currentPowerW(), r.balancesResidual())).toList())
				: null;
		for (var i = 0; i < capped.size(); i++) {
			capped.get(i).setPowerCapW(result == null ? Double.MAX_VALUE : result.caps()[i]);
			capped.get(i).setPeakDemandW(result == null ? 0 : result.demands()[i]);
		}
	}

	// The room per phase for the switch-on advice (Switch-on Advice spec, 2027-01-02).
	private void updatePhaseRoom(List<PlanableController> steered, double[] gridPhaseW) {
		var room = gridPhaseW == null ? null
				: PhaseRoom.of(this.config.gridCapacityW() / 3.0, gridPhaseW, steered.stream()
						.map(r -> new PhaseRoom.Resource(r.phaseShares(), r.currentPowerW(), r.peakSupportW()))
						.toList());
		this.phaseRoom = room;
		var now = new PhaseRoomProvider.ChannelId[] { PhaseRoomProvider.ChannelId.ROOM_NOW_L1,
				PhaseRoomProvider.ChannelId.ROOM_NOW_L2, PhaseRoomProvider.ChannelId.ROOM_NOW_L3 };
		var steeredIds = new PhaseRoomProvider.ChannelId[] { PhaseRoomProvider.ChannelId.ROOM_STEERED_L1,
				PhaseRoomProvider.ChannelId.ROOM_STEERED_L2, PhaseRoomProvider.ChannelId.ROOM_STEERED_L3 };
		var battery = new PhaseRoomProvider.ChannelId[] { PhaseRoomProvider.ChannelId.ROOM_BATTERY_L1,
				PhaseRoomProvider.ChannelId.ROOM_BATTERY_L2, PhaseRoomProvider.ChannelId.ROOM_BATTERY_L3 };
		for (var p = 0; p < 3; p++) {
			this.channel(now[p]).setNextValue(room == null ? null : round1(room.nowA()[p]));
			this.channel(steeredIds[p]).setNextValue(room == null ? null : round1(room.steeredA()[p]));
			this.channel(battery[p]).setNextValue(room == null ? null : round1(room.batteryA()[p]));
		}
	}

	private static double round1(double a) {
		return Math.round(a * 10) / 10.0;
	}

	@Override
	public PhaseRoom phaseRoom() {
		return this.phaseRoom;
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

	/**
	 * The base load forecast from {@code now}'s slot, per slot
	 * {@code [total, l1, l2, l3]}: the same quarter on the previous days of the
	 * site's measured consumption (which also holds the planned consumers, so
	 * it errs on the safe side), else the flat base load evenly.
	 */
	private double[][] baseLoadForecast(Instant now, int slotCount) {
		var days = this.config.loadForecastDays();
		var start = currentSlotStart(now);
		if (days > 0 && this.timedata != null && Duration.between(this.historyAt, now).toMinutes() >= 60) {
			this.historyAt = now;
			this.history = this.readHistory(start, days);
		}
		var h = days > 0 && this.history != null ? this.history : new ConsumptionHistory(SLOT_DURATION_SECONDS);
		return h.forecast(start, slotCount, days, this.config.baseLoadW());
	}

	private static final String[] CONSUMPTION = { "ConsumptionActivePower", "ConsumptionActivePowerL1",
			"ConsumptionActivePowerL2", "ConsumptionActivePowerL3" };

	private ConsumptionHistory readHistory(Instant start, int days) {
		var out = new ConsumptionHistory(SLOT_DURATION_SECONDS);
		try {
			var zone = ZoneId.systemDefault();
			var channels = new java.util.TreeSet<ChannelAddress>();
			for (var c : CONSUMPTION) {
				channels.add(new ChannelAddress("_sum", c));
			}
			var data = this.timedata.queryHistoricData(null, start.minus(Duration.ofDays(days)).atZone(zone),
					start.atZone(zone), channels, new Resolution(SLOT_DURATION_SECONDS / 60, ChronoUnit.MINUTES));
			if (data == null) {
				return out;
			}
			for (var e : data.entrySet()) {
				var v = new Double[4];
				for (var i = 0; i < 4; i++) {
					var j = e.getValue().get(new ChannelAddress("_sum", CONSUMPTION[i]));
					v[i] = j == null || !j.isJsonPrimitive() ? null : j.getAsDouble();
				}
				out.put(e.getKey().toInstant(), v[0], v[1], v[2], v[3]);
			}
		} catch (OpenemsNamedException | RuntimeException e) {
			this.logWarn(this.log, "Load forecast: no history (" + e.getMessage() + "), the flat base load is used");
		}
		return out;
	}
}
