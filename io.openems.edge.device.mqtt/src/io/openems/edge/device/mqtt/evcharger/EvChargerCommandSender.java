package io.openems.edge.device.mqtt.evcharger;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Decides when to send the wanted state to an EV charger behind a driver
 * (EV-Charging Controller spec, MQTT contract, 2027-01-01), builds the
 * {@code set-charging} envelope and tracks its acknowledgement.
 *
 * <p>
 * A command always carries the whole wanted state (charging, current per
 * phase, phases), so the driver needs no memory. It is sent on a change (at
 * most once per minimum interval, except a pause, which goes at once), again
 * after the resend interval so a restarted driver gets it, and again after
 * the ack timeout when unacknowledged or failed.
 *
 * <p>
 * Plain Java, no OpenEMS dependencies, so it is unit-testable on its own.
 */
public class EvChargerCommandSender {

	/** The wanted state. */
	public record Wanted(boolean charging, double currentA, int phases) {
	}

	private final String deviceId;
	private final String source;
	private final Duration minInterval;
	private final Duration resendInterval;
	private final Duration ackTimeout;
	private final Supplier<String> commandIds;

	private Wanted last;
	private Instant lastSentAt;
	private String pendingCommandId;
	private boolean lastFailed;
	private String lastFailure;

	/**
	 * Creates the sender.
	 *
	 * @param deviceId       the charger the commands are for
	 * @param source         who sends them, e.g. the Component-ID
	 * @param minInterval    the shortest time between two changes
	 * @param resendInterval after this, an unchanged state is sent again
	 * @param ackTimeout     after this without an ack, it is sent again
	 */
	public EvChargerCommandSender(String deviceId, String source, Duration minInterval, Duration resendInterval,
			Duration ackTimeout) {
		this(deviceId, source, minInterval, resendInterval, ackTimeout, () -> UUID.randomUUID().toString());
	}

	EvChargerCommandSender(String deviceId, String source, Duration minInterval, Duration resendInterval,
			Duration ackTimeout, Supplier<String> commandIds) {
		this.deviceId = deviceId;
		this.source = source;
		this.minInterval = minInterval;
		this.resendInterval = resendInterval;
		this.ackTimeout = ackTimeout;
		this.commandIds = commandIds;
	}

	/**
	 * The command to publish now for the wanted state, if any.
	 *
	 * @param now    the current time
	 * @param wanted the wanted state
	 * @return the envelope as JSON, or empty
	 */
	public synchronized Optional<String> next(Instant now, Wanted wanted) {
		if (this.last != null) {
			var elapsed = Duration.between(this.lastSentAt, now);
			var changed = !this.last.equals(wanted);
			var pause = this.last.charging() && !wanted.charging();
			var retry = (this.pendingCommandId != null || this.lastFailed) && elapsed.compareTo(this.ackTimeout) > 0;
			var due = changed ? pause || elapsed.compareTo(this.minInterval) >= 0
					: retry || elapsed.compareTo(this.resendInterval) >= 0;
			if (!due) {
				return Optional.empty();
			}
		}
		this.last = wanted;
		this.lastSentAt = now;
		this.pendingCommandId = this.commandIds.get();
		this.lastFailed = false;
		return Optional.of(this.envelope(now, wanted).toString());
	}

	private JsonObject envelope(Instant now, Wanted wanted) {
		var payload = new JsonObject();
		payload.addProperty("deviceId", this.deviceId);
		payload.addProperty("charging", wanted.charging());
		payload.addProperty("currentA", wanted.currentA());
		payload.addProperty("phases", wanted.phases());
		var envelope = new JsonObject();
		envelope.addProperty("commandId", this.pendingCommandId);
		envelope.addProperty("source", this.source);
		envelope.addProperty("type", "set-charging");
		envelope.addProperty("reason", "openems-plan");
		envelope.add("payload", payload);
		envelope.addProperty("issuedAt", now.toString());
		return envelope;
	}

	/**
	 * Handles a message from the ack topic; acks for other commands are
	 * ignored.
	 *
	 * @param json the ack
	 */
	public synchronized void onAck(String json) {
		JsonObject ack;
		try {
			ack = JsonParser.parseString(json).getAsJsonObject();
		} catch (RuntimeException e) {
			return;
		}
		var commandId = ack.has("commandId") ? ack.get("commandId").getAsString() : null;
		if (commandId == null || !commandId.equals(this.pendingCommandId)) {
			return;
		}
		this.pendingCommandId = null;
		this.lastFailed = !"ok".equals(ack.has("status") ? ack.get("status").getAsString() : null);
		this.lastFailure = this.lastFailed && ack.has("detail") ? ack.get("detail").getAsString() : null;
	}

	/**
	 * Whether the driver reported the last command as failed.
	 *
	 * @return true if it failed
	 */
	public synchronized boolean lastCommandFailed() {
		return this.lastFailed;
	}

	/**
	 * The driver's reason for the last failure.
	 *
	 * @return the detail, or null
	 */
	public synchronized String lastFailure() {
		return this.lastFailure;
	}

	/**
	 * Whether the last command is still unacknowledged after the ack timeout.
	 *
	 * @param now the current time
	 * @return true if so
	 */
	public synchronized boolean unacknowledged(Instant now) {
		return this.pendingCommandId != null && Duration.between(this.lastSentAt, now).compareTo(this.ackTimeout) > 0;
	}
}
