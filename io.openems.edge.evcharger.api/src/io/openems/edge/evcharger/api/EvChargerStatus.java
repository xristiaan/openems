package io.openems.edge.evcharger.api;

import io.openems.common.types.OptionsEnum;

/** What the charger reports about the car. */
public enum EvChargerStatus implements OptionsEnum {
	UNDEFINED(-1, "Undefined"), //
	/** No car plugged in. */
	DISCONNECTED(0, "Disconnected"), //
	/** A car is plugged in, not charging (waiting, or paused by the car). */
	CONNECTED(1, "Connected"), //
	CHARGING(2, "Charging"), //
	/** Paused by the EMS (or the charger's pause). */
	PAUSED(3, "Paused"), //
	/** The car is full or stopped charging itself. */
	FINISHED(4, "Finished"), //
	ERROR(5, "Error");

	private final int value;
	private final String name;

	EvChargerStatus(int value, String name) {
		this.value = value;
		this.name = name;
	}

	@Override
	public int getValue() {
		return this.value;
	}

	@Override
	public String getName() {
		return this.name;
	}

	@Override
	public OptionsEnum getUndefined() {
		return UNDEFINED;
	}

	/**
	 * Whether a car is plugged in.
	 *
	 * @return true unless disconnected or unknown
	 */
	public boolean plugged() {
		return this == CONNECTED || this == CHARGING || this == PAUSED || this == FINISHED;
	}

	/**
	 * The status from the MQTT state's text.
	 *
	 * @param text e.g. "charging"; null if unknown
	 * @return the status
	 */
	public static EvChargerStatus fromText(String text) {
		if (text == null) {
			return UNDEFINED;
		}
		return switch (text.trim().toLowerCase(java.util.Locale.ROOT)) {
		case "disconnected" -> DISCONNECTED;
		case "connected" -> CONNECTED;
		case "charging" -> CHARGING;
		case "paused" -> PAUSED;
		case "finished" -> FINISHED;
		case "error" -> ERROR;
		default -> UNDEFINED;
		};
	}
}
