package io.openems.edge.controller.switchonadvice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonParser;

import io.openems.edge.scheduling.planning.advice.PhaseRoom;
import io.openems.edge.scheduling.planning.advice.SwitchOnAdvice.Advice;

public class AdviceMessagesTest {

	private static final Instant T = Instant.parse("2027-01-08T18:00:00Z");

	private static AdviceMessages messages() {
		var n = new int[1];
		return new AdviceMessages("sauna", "ctrlSwitchOnAdvice0", () -> "c" + ++n[0]);
	}

	@Test
	void theStateOnAChangeAndEveryMinute() {
		var m = messages();
		var room = PhaseRoom.of(5750, new double[] { 4600, 2760, 2760 }, List.of());
		var json = JsonParser.parseString(m.state(T, Advice.RED, 0, room, false).orElseThrow()).getAsJsonObject();
		assertEquals("red", json.get("advice").getAsString());
		assertEquals("L1", json.get("fullestPhase").getAsString());
		assertEquals(5.0, json.getAsJsonArray("roomA").get(0).getAsDouble(), 1e-9);
		// the room alone changed: with the minute
		var other = PhaseRoom.of(5750, new double[] { 4370, 2760, 2760 }, List.of());
		assertTrue(m.state(T.plusSeconds(5), Advice.RED, 0, other, false).isEmpty());
		assertTrue(m.state(T.plusSeconds(60), Advice.RED, 0, other, false).isPresent());
		// the advice changed: at once
		assertTrue(m.state(T.plusSeconds(61), Advice.GREEN, 0, other, false).isPresent());
	}

	@Test
	void theCommandOnAChangeAndEvery30Seconds() {
		var m = messages();
		var c = JsonParser.parseString(m.command(T, false).orElseThrow()).getAsJsonObject();
		assertEquals("set-allow", c.get("type").getAsString());
		assertFalse(c.getAsJsonObject("payload").get("allow").getAsBoolean());
		assertTrue(m.command(T.plusSeconds(10), false).isEmpty());
		assertTrue(m.command(T.plusSeconds(11), true).isPresent()); // c2
		assertTrue(m.command(T.plusSeconds(41), true).isPresent()); // heartbeat, still c2
		assertTrue(m.unacknowledged(T.plusSeconds(72)));
		m.onAck("{\"commandId\":\"c2\",\"status\":\"ok\"}");
		assertFalse(m.unacknowledged(T.plusSeconds(72)));
	}
}
