package io.openems.edge.controller.switchonadvice;

import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.time.Duration;
import java.time.Instant;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.referencetarget.GenerateTargetsFromReferences;
import io.openems.edge.bridge.mqtt.api.BridgeMqtt;
import io.openems.edge.bridge.mqtt.api.BridgeMqtt.MqttSubscription;
import io.openems.edge.bridge.mqtt.api.QoS;
import io.openems.edge.common.channel.BooleanWriteChannel;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.scheduling.api.PhaseRoomProvider;
import io.openems.edge.scheduling.planning.advice.PhaseRoom;
import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice;
import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice.BlockMode;

/**
 * Switch-on advice for one manually switched load (Switch-on Advice spec,
 * 2027-01-02). Every cycle: the central guard's room per phase (the Scheduling
 * DP Controller) and the load's own meter give green / orange / red
 * ({@link SwitchOnAdvice}, shared with the simulator), published on
 * {@code energypro/advice/{loadId}/state}; in a block mode also the allow /
 * block command for the switching device. What shows it (a Shelly with a lamp
 * at the switch, Homey, the app) is a driver behind the topic.
 */
@Designate(ocd = Config.class, factory = true)
@GenerateTargetsFromReferences("mqtt")
@Component(//
		name = "Controller.SwitchOnAdvice", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class ControllerSwitchOnAdviceImpl extends AbstractOpenemsComponent
		implements ControllerSwitchOnAdvice, Controller, OpenemsComponent {

	@Reference
	private ComponentManager componentManager;

	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY, //
			target = "(&(id=${config.mqtt_id})(enabled=true))")
	private BridgeMqtt mqtt;

	private Config config;
	private SwitchOnAdvice advice;
	private AdviceMessages messages;
	private MqttSubscription ackSubscription;

	public ControllerSwitchOnAdviceImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values(), //
				ControllerSwitchOnAdvice.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.config = config;
		this.advice = new SwitchOnAdvice(SwitchOnAdvice.loadCurrentA(config.powerKw() * 1000, config.phases()),
				Duration.ofSeconds(config.delaySeconds()), config.mode(), Duration.ofSeconds(config.shedDelaySeconds()),
				Duration.ofSeconds(config.resumeDelaySeconds()), config.autoResume());
		this.messages = new AdviceMessages(config.loadId(), config.id());
		if (config.mode() != BlockMode.ADVISE) {
			var messages = this.messages;
			this.ackSubscription = this.mqtt.subscribe(this.topic(config.ackTopic()),
					message -> messages.onAck(message.payloadAsString()));
		}
	}

	@Override
	@Deactivate
	protected void deactivate() {
		if (this.ackSubscription != null) {
			this.ackSubscription.unsubscribe();
			this.ackSubscription = null;
		}
		super.deactivate();
	}

	private String topic(String template) {
		return template.replace("{loadId}", this.config.loadId());
	}

	@Override
	public void run() throws OpenemsNamedException {
		var now = Instant.now(this.componentManager.getClock());
		BooleanWriteChannel reset = this.channel(ControllerSwitchOnAdvice.ChannelId.RESET);
		if (reset.getNextWriteValueAndReset().orElse(false)) {
			this.advice.reset();
		}

		var room = this.room();
		var loadW = this.loadPowerW();
		var running = loadW != null
				&& loadW > this.config.powerKw() * 1000 * this.config.runningThresholdPct() / 100.0;
		var shown = this.advice.update(now, room, running);
		var allow = this.advice.allow(running);

		this.channel(ControllerSwitchOnAdvice.ChannelId.ADVICE).setNextValue(shown.name());
		var fullest = this.advice.fullestPhase();
		this.channel(ControllerSwitchOnAdvice.ChannelId.FULLEST_PHASE).setNextValue(fullest < 0 ? null : fullest + 1);
		this.channel(ControllerSwitchOnAdvice.ChannelId.RUNNING).setNextValue(running);
		this.channel(ControllerSwitchOnAdvice.ChannelId.LOAD_POWER).setNextValue(loadW);
		this.channel(ControllerSwitchOnAdvice.ChannelId.ALLOWED).setNextValue(allow);
		this.channel(ControllerSwitchOnAdvice.ChannelId.SHED).setNextValue(this.advice.shed());
		this.channel(ControllerSwitchOnAdvice.ChannelId.NO_METER).setNextValue(loadW == null);
		this.channel(ControllerSwitchOnAdvice.ChannelId.NO_ROOM).setNextValue(room == null);

		this.messages.state(now, shown, fullest, room, running).ifPresent(
				json -> this.mqtt.publish(this.topic(this.config.stateTopic()), json, QoS.AT_LEAST_ONCE, true));
		if (this.config.mode() != BlockMode.ADVISE) {
			this.messages.command(now, allow)
					.ifPresent(json -> this.mqtt.publish(this.topic(this.config.commandTopic()), json));
			this.channel(ControllerSwitchOnAdvice.ChannelId.COMMAND_UNACKNOWLEDGED)
					.setNextValue(this.messages.unacknowledged(now));
		}
	}

	private PhaseRoom room() {
		try {
			PhaseRoomProvider provider = this.componentManager.getComponent(this.config.roomProvider_id());
			return provider.isEnabled() ? provider.phaseRoom() : null;
		} catch (OpenemsNamedException | ClassCastException e) {
			return null;
		}
	}

	private Integer loadPowerW() {
		if (this.config.meter_id() == null || this.config.meter_id().isBlank()) {
			return null;
		}
		try {
			ElectricityMeter meter = this.componentManager.getComponent(this.config.meter_id());
			return meter.getActivePower().get();
		} catch (OpenemsNamedException | ClassCastException e) {
			return null;
		}
	}
}
