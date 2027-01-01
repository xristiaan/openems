package io.openems.edge.controller.switchonadvice;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.scheduling.planning.advice.PhaseRoom;
import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice.Advice;

/**
 * The MQTT messages of the switch-on advice (spec, 2027-01-02): the state,
 * on a change and at least every minute (retained), and in a block mode the
 * allow / block command, on a change and every 30 seconds (the switching
 * device's fallback starts when it stays away for 2 minutes), with its ack.
 * Plain Java, tested without OpenEMS.
 */
final class AdviceMessages {

	static final Duration STATE_EVERY = Duration.ofSeconds(60);
	static final Duration COMMAND_EVERY = Duration.ofSeconds(30);
	static final Duration ACK_TIMEOUT = Duration.ofSeconds(60);

	private final String loadId;
	private final String source;
	private final Supplier<String> commandIds;

	private String lastState;
	private Instant lastStateAt;
	private Boolean lastAllow;
	private Instant lastCommandAt;
	private String pendingCommandId;
	private Instant pendingSince;

	AdviceMessages(String loadId, String source) {
		this(loadId, source, () -> UUID.randomUUID().toString());
	}

	AdviceMessages(String loadId, String source, Supplier<String> commandIds) {
		this.loadId = loadId;
		this.source = source;
		this.commandIds = commandIds;
	}

	/**
	 * The state message, if it is due.
	 *
	 * @param now          the time
	 * @param advice       the advice
	 * @param fullestPhase 0-2 or -1
	 * @param room         the room, or null
	 * @param running      whether the load runs
	 * @return the JSON, or empty
	 */
	Optional<String> state(Instant now, Advice advice, int fullestPhase, PhaseRoom room, boolean running) {
		var json = new JsonObject();
		json.addProperty("loadId", this.loadId);
		json.addProperty("advice", advice.name().toLowerCase(Locale.ROOT));
		if (fullestPhase >= 0) {
			json.addProperty("fullestPhase", "L" + (fullestPhase + 1));
		}
		if (room != null) {
			var a = new JsonArray();
			for (var p = 0; p < 3; p++) {
				a.add(Math.round((room.steeredA()[p] + room.batteryA()[p]) * 10) / 10.0);
			}
			json.add("roomA", a);
		}
		json.addProperty("running", running);
		var key = json.toString();
		// a change in the room alone is sent with the minute, not every cycle
		if (this.lastState != null && sameAdvice(key, this.lastState) && this.lastStateAt != null
				&& Duration.between(this.lastStateAt, now).compareTo(STATE_EVERY) < 0) {
			return Optional.empty();
		}
		this.lastState = key;
		this.lastStateAt = now;
		json.addProperty("issuedAt", now.toString());
		return Optional.of(json.toString());
	}

	private static boolean sameAdvice(String a, String b) {
		var x = JsonParser.parseString(a).getAsJsonObject();
		var y = JsonParser.parseString(b).getAsJsonObject();
		return x.get("advice").equals(y.get("advice")) && x.get("running").equals(y.get("running"))
				&& Objects.equals(x.get("fullestPhase"), y.get("fullestPhase"));
	}

	/**
	 * The allow / block command, if it is due.
	 *
	 * @param now   the time
	 * @param allow whether the load may run
	 * @return the JSON, or empty
	 */
	Optional<String> command(Instant now, boolean allow) {
		if (this.lastAllow != null && this.lastAllow == allow
				&& Duration.between(this.lastCommandAt, now).compareTo(COMMAND_EVERY) < 0) {
			return Optional.empty();
		}
		if (this.lastAllow == null || this.lastAllow != allow || this.pendingCommandId == null) {
			this.pendingCommandId = this.commandIds.get();
			this.pendingSince = now;
		}
		this.lastAllow = allow;
		this.lastCommandAt = now;
		var payload = new JsonObject();
		payload.addProperty("loadId", this.loadId);
		payload.addProperty("allow", allow);
		var json = new JsonObject();
		json.addProperty("commandId", this.pendingCommandId);
		json.addProperty("source", this.source);
		json.addProperty("type", "set-allow");
		json.add("payload", payload);
		json.addProperty("issuedAt", now.toString());
		return Optional.of(json.toString());
	}

	/**
	 * Handles an ack.
	 *
	 * @param json the ack
	 */
	synchronized void onAck(String json) {
		try {
			var ack = JsonParser.parseString(json).getAsJsonObject();
			if (ack.has("commandId") && ack.get("commandId").getAsString().equals(this.pendingCommandId)
					&& ack.has("status") && "ok".equals(ack.get("status").getAsString())) {
				this.pendingCommandId = null;
			}
		} catch (RuntimeException e) {
			// not an ack
		}
	}

	/**
	 * Whether the last command is unacknowledged after the ack timeout.
	 *
	 * @param now the time
	 * @return true if so
	 */
	synchronized boolean unacknowledged(Instant now) {
		return this.pendingCommandId != null && this.pendingSince != null
				&& Duration.between(this.pendingSince, now).compareTo(ACK_TIMEOUT) > 0;
	}
}
