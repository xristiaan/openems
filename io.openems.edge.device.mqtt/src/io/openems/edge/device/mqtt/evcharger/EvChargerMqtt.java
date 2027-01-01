package io.openems.edge.device.mqtt.evcharger;

import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.device.mqtt.common.MqttDevice;
import io.openems.edge.evcharger.api.EvCharger;
import io.openems.edge.meter.api.ElectricityMeter;

/** An EV charger reached over MQTT through a driver. */
public interface EvChargerMqtt extends EvCharger, ElectricityMeter, MqttDevice, OpenemsComponent {
}
