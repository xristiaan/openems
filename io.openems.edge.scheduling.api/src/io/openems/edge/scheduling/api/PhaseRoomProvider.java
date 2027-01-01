package io.openems.edge.scheduling.api;

import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.scheduling.planning.advice.PhaseRoom;

/**
 * The central guard's room on the connection per phase (Switch-on Advice
 * spec, 2027-01-02), for the switch-on advice of manually switched loads and
 * anything else that wants to know whether a load fits.
 */
public interface PhaseRoomProvider extends OpenemsComponent {

	enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		ROOM_NOW_L1(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_NOW_L2(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_NOW_L3(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		/** The room once the EMS has turned down what it steers. */
		ROOM_STEERED_L1(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_STEERED_L2(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_STEERED_L3(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		/** What the battery's peak reserve adds on top. */
		ROOM_BATTERY_L1(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_BATTERY_L2(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE)), //
		ROOM_BATTERY_L3(Doc.of(OpenemsType.DOUBLE).unit(Unit.AMPERE));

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
	 * The room of the last cycle.
	 *
	 * @return the room, or null when unknown (no grid meter per phase)
	 */
	PhaseRoom phaseRoom();
}
