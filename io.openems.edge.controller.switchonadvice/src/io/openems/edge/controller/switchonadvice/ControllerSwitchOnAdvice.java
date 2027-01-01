package io.openems.edge.controller.switchonadvice;

import io.openems.common.channel.AccessMode;
import io.openems.common.channel.Level;
import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;

public interface ControllerSwitchOnAdvice extends Controller, OpenemsComponent {

	enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		/** UNKNOWN, GREEN, ORANGE or RED. */
		ADVICE(Doc.of(OpenemsType.STRING)),

		/** The load's fullest phase, 1-3. */
		FULLEST_PHASE(Doc.of(OpenemsType.INTEGER)),

		/** Whether the load runs (from its meter). */
		RUNNING(Doc.of(OpenemsType.BOOLEAN)),

		/** Block modes: whether the load may run. */
		ALLOWED(Doc.of(OpenemsType.BOOLEAN)),

		/** The load's power from its meter. */
		LOAD_POWER(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT)),

		/** After a cut with manual resume: write true to allow the load again. */
		RESET(Doc.of(OpenemsType.BOOLEAN) //
				.accessMode(AccessMode.WRITE_ONLY)),

		SHED(Doc.of(Level.WARNING) //
				.text("The load was cut: a phase stayed above the main fuse")),

		NO_METER(Doc.of(Level.WARNING) //
				.text("The load has no meter reading: the advice counts it as off")),

		NO_ROOM(Doc.of(Level.INFO) //
				.text("No room per phase from the central guard: advice unknown")),

		COMMAND_UNACKNOWLEDGED(Doc.of(Level.WARNING) //
				.text("The switching device does not acknowledge"));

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
