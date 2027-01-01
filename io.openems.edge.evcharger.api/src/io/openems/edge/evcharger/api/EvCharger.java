package io.openems.edge.evcharger.api;

import io.openems.common.channel.AccessMode;
import io.openems.common.channel.PersistencePriority;
import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.BooleanWriteChannel;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.channel.EnumReadChannel;
import io.openems.edge.common.channel.IntegerReadChannel;
import io.openems.edge.common.channel.IntegerWriteChannel;
import io.openems.edge.common.channel.LongReadChannel;
import io.openems.edge.common.component.OpenemsComponent;

/**
 * An EV charger (EV-Charging Controller spec, 2027-01-01): what the controller
 * sends it is the same whatever the connection (a driver behind MQTT for a
 * cloud API, a Homey app, Modbus, OCPP): charging or paused, the current per
 * phase and the number of phases. Its power and current per phase are on the
 * ElectricityMeter the device also is.
 *
 * <p>
 * The written values are read back on the same channels (what the charger
 * reports), so the controller sees what is in effect.
 */
public interface EvCharger extends OpenemsComponent {

	enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		/** Charging allowed (true) or paused (false); the car stays plugged in. */
		CHARGING_ENABLED(Doc.of(OpenemsType.BOOLEAN) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH)),

		/** The current per phase, in mA. */
		SET_CURRENT(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIAMPERE) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH)),

		/** The number of phases, 1 or 3 (acted on only by a charger that can switch). */
		PHASES(Doc.of(OpenemsType.INTEGER) //
				.accessMode(AccessMode.READ_WRITE)),

		/** What the charger reports about the car. */
		STATUS(Doc.of(EvChargerStatus.values()) //
				.persistencePriority(PersistencePriority.HIGH)),

		/** The energy charged in this session, in Wh. */
		SESSION_ENERGY(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS)),

		/** The car's state of charge, if the charger knows it, in %. */
		CAR_SOC(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.PERCENT)),

		/**
		 * The shortest time between two current changes the charger allows, in
		 * seconds (Zaptec: 900); 0 or undefined: any time.
		 */
		MIN_CURRENT_INTERVAL(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.SECONDS));

		private final Doc doc;

		ChannelId(Doc doc) {
			this.doc = doc;
		}

		@Override
		public Doc doc() {
			return this.doc;
		}
	}

	/**
	 * Gets the channel for {@link ChannelId#CHARGING_ENABLED}.
	 *
	 * @return the channel
	 */
	default BooleanWriteChannel getChargingEnabledChannel() {
		return this.channel(ChannelId.CHARGING_ENABLED);
	}

	/**
	 * Gets the channel for {@link ChannelId#SET_CURRENT}.
	 *
	 * @return the channel
	 */
	default IntegerWriteChannel getSetCurrentChannel() {
		return this.channel(ChannelId.SET_CURRENT);
	}

	/**
	 * Gets the channel for {@link ChannelId#PHASES}.
	 *
	 * @return the channel
	 */
	default IntegerWriteChannel getPhasesChannel() {
		return this.channel(ChannelId.PHASES);
	}

	/**
	 * The charger's status.
	 *
	 * @return the status
	 */
	default EvChargerStatus getStatus() {
		EnumReadChannel channel = this.channel(ChannelId.STATUS);
		return channel.value().asEnum();
	}

	/**
	 * Gets the channel for {@link ChannelId#SESSION_ENERGY}.
	 *
	 * @return the channel
	 */
	default LongReadChannel getSessionEnergyChannel() {
		return this.channel(ChannelId.SESSION_ENERGY);
	}

	/**
	 * Gets the channel for {@link ChannelId#CAR_SOC}.
	 *
	 * @return the channel
	 */
	default IntegerReadChannel getCarSocChannel() {
		return this.channel(ChannelId.CAR_SOC);
	}

	/**
	 * Gets the channel for {@link ChannelId#MIN_CURRENT_INTERVAL}.
	 *
	 * @return the channel
	 */
	default IntegerReadChannel getMinCurrentIntervalChannel() {
		return this.channel(ChannelId.MIN_CURRENT_INTERVAL);
	}
}
