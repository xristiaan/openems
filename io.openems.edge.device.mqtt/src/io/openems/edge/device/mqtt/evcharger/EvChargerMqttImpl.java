package io.openems.edge.device.mqtt.evcharger;

import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.referencetarget.GenerateTargetsFromReferences;
import io.openems.common.types.MeterType;
import io.openems.edge.bridge.mqtt.api.BridgeMqtt;
import io.openems.edge.bridge.mqtt.api.BridgeMqtt.MqttSubscription;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.device.mqtt.common.DeviceLink;
import io.openems.edge.device.mqtt.common.DeviceReadings;
import io.openems.edge.device.mqtt.common.MqttDevice;
import io.openems.edge.evcharger.api.EvCharger;
import io.openems.edge.evcharger.api.EvChargerStatus;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.timedata.api.Timedata;
import io.openems.edge.timedata.api.TimedataProvider;
import io.openems.edge.timedata.api.utils.CalculateEnergyFromPower;

/**
 * An EV charger behind a driver, reached over MQTT (EV-Charging Controller
 * spec, MQTT contract, 2027-01-01). Its state topic gives the status, power,
 * current per phase, session energy and, if known, the car's SoC and the
 * shortest time between current changes; what the EV-Charging Controller
 * writes to the {@link EvCharger} Channels is sent as one {@code set-charging}
 * command with the whole wanted state ({@link EvChargerCommandSender}).
 */
@Designate(ocd = Config.class, factory = true)
@GenerateTargetsFromReferences("mqtt")
@Component(//
		name = "EvCharger.Mqtt", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE)
@EventTopics({ //
		EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE, //
		EdgeEventConstants.TOPIC_CYCLE_EXECUTE_WRITE, //
		EdgeEventConstants.TOPIC_CYCLE_AFTER_PROCESS_IMAGE //
})
public class EvChargerMqttImpl extends AbstractOpenemsComponent
		implements EvChargerMqtt, EvCharger, ElectricityMeter, MqttDevice, OpenemsComponent, TimedataProvider,
		EventHandler {

	private final CalculateEnergyFromPower calculateConsumptionEnergy = new CalculateEnergyFromPower(this,
			ElectricityMeter.ChannelId.ACTIVE_CONSUMPTION_ENERGY);

	@Reference
	private ComponentManager componentManager;

	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY, //
			target = "(&(id=${config.mqtt_id})(enabled=true))")
	private BridgeMqtt mqtt;

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = OPTIONAL)
	private volatile Timedata timedata = null;

	private Config config;
	private DeviceLink link;
	private EvChargerCommandSender sender;
	private final List<MqttSubscription> subscriptions = new ArrayList<>();

	public EvChargerMqttImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ElectricityMeter.ChannelId.values(), //
				EvCharger.ChannelId.values(), //
				MqttDevice.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.config = config;
		var readings = new DeviceReadings("measure_power", "car_soc", false,
				Duration.ofSeconds(config.staleAfterSeconds()));
		this.link = new DeviceLink(this.mqtt, config.deviceId(), config.stateTopic(), "", "", readings, null);
		if (config.commandsEnabled()) {
			this.sender = new EvChargerCommandSender(config.deviceId(), config.id(),
					Duration.ofSeconds(config.minCommandIntervalSeconds()), Duration.ofSeconds(config.resendSeconds()),
					Duration.ofSeconds(config.ackTimeoutSeconds()));
			var sender = this.sender;
			this.subscriptions.add(this.mqtt.subscribe(config.ackTopic().replace(DeviceLink.DEVICE_ID_PLACEHOLDER,
					config.deviceId()), message -> sender.onAck(message.payloadAsString())));
		}
	}

	@Override
	@Deactivate
	protected void deactivate() {
		if (this.link != null) {
			this.link.close();
			this.link = null;
		}
		this.subscriptions.forEach(MqttSubscription::unsubscribe);
		this.subscriptions.clear();
		this.sender = null;
		super.deactivate();
	}

	@Override
	public void handleEvent(Event event) {
		if (!this.isEnabled() || this.link == null) {
			return;
		}
		var now = Instant.now(this.componentManager.getClock());
		switch (event.getTopic()) {
		case EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE -> this.updateReadings(now);
		case EdgeEventConstants.TOPIC_CYCLE_EXECUTE_WRITE -> this.sendCommands(now);
		case EdgeEventConstants.TOPIC_CYCLE_AFTER_PROCESS_IMAGE -> this.updateEnergy(now);
		}
	}

	private void updateReadings(Instant now) {
		var r = this.link.readings();
		var power = r.powerW(now);
		this._setActivePower(power);
		var currents = new Double[] { r.number("current_l1", now), r.number("current_l2", now),
				r.number("current_l3", now) };
		var perPhase = phasePowers(power, currents, this.config.phases());
		this._setActivePowerL1(perPhase[0]);
		this._setActivePowerL2(perPhase[1]);
		this._setActivePowerL3(perPhase[2]);
		this._setCurrentL1(milliAmps(currents[0]));
		this._setCurrentL2(milliAmps(currents[1]));
		this._setCurrentL3(milliAmps(currents[2]));
		var status = EvChargerStatus.fromText(r.text("status", now));
		if (Boolean.FALSE.equals(r.bool("online", now))) {
			status = EvChargerStatus.UNDEFINED;
		}
		this.channel(EvCharger.ChannelId.STATUS).setNextValue(status);
		this.getChargingEnabledChannel().setNextValue(status == EvChargerStatus.UNDEFINED ? null
				: status != EvChargerStatus.PAUSED);
		this.getSetCurrentChannel().setNextValue(milliAmps(r.number("current_set", now)));
		var phases = r.number("phases", now);
		this.getPhasesChannel().setNextValue(phases == null ? null : (int) Math.round(phases));
		var session = r.number("session_energy", now);
		this.getSessionEnergyChannel().setNextValue(session == null ? null : Math.round(session * 1000));
		this.getCarSocChannel().setNextValue(r.soc(now));
		var interval = r.number("min_current_interval_s", now);
		this.getMinCurrentIntervalChannel().setNextValue(interval == null ? null : (int) Math.round(interval));
		this.link.updateChannels(this, now);
	}

	// What the Controller writes this cycle, as one command with the whole state.
	private void sendCommands(Instant now) {
		var charging = this.getChargingEnabledChannel().getNextWriteValueAndReset().orElse(null);
		var currentMa = this.getSetCurrentChannel().getNextWriteValueAndReset().orElse(null);
		var phases = this.getPhasesChannel().getNextWriteValueAndReset().orElse(null);
		var sender = this.sender;
		if (sender == null || charging == null) {
			return;
		}
		var wanted = new EvChargerCommandSender.Wanted(charging, currentMa == null ? 0 : currentMa / 1000.0,
				phases == null ? phaseCount(this.config.phases()) : phases);
		sender.next(now, wanted).ifPresent(json -> this.mqtt.publish(this.config.commandTopic()
				.replace(DeviceLink.DEVICE_ID_PLACEHOLDER, this.config.deviceId()), json));
		this.channel(MqttDevice.ChannelId.COMMAND_FAILED).setNextValue(sender.lastCommandFailed());
		this.channel(MqttDevice.ChannelId.COMMAND_UNACKNOWLEDGED).setNextValue(sender.unacknowledged(now));
	}

	private void updateEnergy(Instant now) {
		var kwh = this.link.readings().number("meter_power", now);
		if (kwh == null) {
			this.calculateConsumptionEnergy.update(this.getActivePower().get());
			return;
		}
		this._setActiveConsumptionEnergy(Math.round(kwh * 1000));
	}

	/**
	 * The number of phases of a phase list such as "L1L2L3" or "L2".
	 *
	 * @param phases the list
	 * @return 1 or 3
	 */
	static int phaseCount(String phases) {
		var n = 0;
		for (var p : new String[] { "L1", "L2", "L3" }) {
			if (phases != null && phases.contains(p)) {
				n++;
			}
		}
		return n == 1 ? 1 : 3;
	}

	/**
	 * The power per phase: by the measured currents where known, else over the
	 * configured phases.
	 *
	 * @param powerW   the total power, or null
	 * @param currents the current per phase (A), each possibly null
	 * @param phases   the configured phases
	 * @return the power per phase, each null when the total is unknown
	 */
	static Integer[] phasePowers(Integer powerW, Double[] currents, String phases) {
		var out = new Integer[3];
		if (powerW == null) {
			return out;
		}
		var sum = 0.0;
		var known = true;
		for (var c : currents) {
			if (c == null) {
				known = false;
			} else {
				sum += Math.max(0, c);
			}
		}
		for (var p = 0; p < 3; p++) {
			double share;
			if (known && sum > 0.5) {
				share = Math.max(0, currents[p]) / sum;
			} else {
				var on = phases != null && phases.contains("L" + (p + 1));
				share = phaseCount(phases) == 3 ? 1.0 / 3 : on ? 1 : 0;
			}
			out[p] = (int) Math.round(powerW * share);
		}
		return out;
	}

	private static Integer milliAmps(Double a) {
		return a == null ? null : (int) Math.round(a * 1000);
	}

	@Override
	public String debugLog() {
		return this.getStatus().getName() + "|" + this.getActivePower().asString() + "|Set:"
				+ this.getSetCurrentChannel().value().asString();
	}

	@Override
	public MeterType getMeterType() {
		return this.config.type();
	}

	@Override
	public Timedata getTimedata() {
		return this.timedata;
	}
}
