package io.openems.edge.controller.ev;

import io.openems.common.channel.Level;
import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;

public interface ControllerEv extends Controller, OpenemsComponent {

	enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		/** The mode being executed. */
		PLANNED_MODE(Doc.of(OpenemsType.STRING)),

		/** The current sent to the charger, in A (0: paused or off). */
		CHARGE_CURRENT(Doc.of(OpenemsType.DOUBLE) //
				.unit(Unit.AMPERE)),

		/** The car's SoC: reported, or estimated from the session energy, in %. */
		ESTIMATED_SOC(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.PERCENT)),

		/** Paused by the phase guard: no room for the minimum current. */
		PAUSED_BY_GUARD(Doc.of(Level.INFO) //
				.text("Paused: no room on the main fuse for the minimum current")),

		/** The charger gives no state. */
		CHARGER_UNKNOWN(Doc.of(Level.WARNING) //
				.text("The EV charger gives no state"));

		private final Doc doc;

		ChannelId(Doc doc) {
			this.doc = doc;
		}

		@Override
		public Doc doc() {
			return this.doc;
		}
	}
}
