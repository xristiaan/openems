package io.openems.edge.device.mqtt.evcharger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonParser;

public class EvChargerCommandSenderTest {

	private static final Instant T = Instant.parse("2027-01-08T18:00:00Z");

	private static EvChargerCommandSender sender() {
		var n = new int[1];
		return new EvChargerCommandSender("zaptec-1", "evcs0", Duration.ofSeconds(10), Duration.ofMinutes(5),
				Duration.ofSeconds(60), () -> "c" + ++n[0]);
	}

	@Test
	void theWholeStateOnAChange() {
		var s = sender();
		var json = s.next(T, new EvChargerCommandSender.Wanted(true, 10, 3)).orElseThrow();
		var e = JsonParser.parseString(json).getAsJsonObject();
		assertEquals("set-charging", e.get("type").getAsString());
		var p = e.getAsJsonObject("payload");
		assertEquals("zaptec-1", p.get("deviceId").getAsString());
		assertTrue(p.get("charging").getAsBoolean());
		assertEquals(10, p.get("currentA").getAsDouble());
		assertEquals(3, p.get("phases").getAsInt());
		// the same again: nothing; a change within the minimum interval: later
		assertTrue(s.next(T.plusSeconds(1), new EvChargerCommandSender.Wanted(true, 10, 3)).isEmpty());
		assertTrue(s.next(T.plusSeconds(2), new EvChargerCommandSender.Wanted(true, 12, 3)).isEmpty());
		assertTrue(s.next(T.plusSeconds(11), new EvChargerCommandSender.Wanted(true, 12, 3)).isPresent());
	}

	@Test
	void aPauseGoesAtOnce() {
		var s = sender();
		s.next(T, new EvChargerCommandSender.Wanted(true, 10, 3));
		assertTrue(s.next(T.plusSeconds(1), new EvChargerCommandSender.Wanted(false, 10, 3)).isPresent());
	}

	@Test
	void resentWhenUnacknowledgedAndAfterTheResendInterval() {
		var s = sender();
		var w = new EvChargerCommandSender.Wanted(true, 10, 3);
		s.next(T, w);
		assertFalse(s.unacknowledged(T.plusSeconds(30)));
		assertTrue(s.unacknowledged(T.plusSeconds(61)));
		assertTrue(s.next(T.plusSeconds(61), w).isPresent()); // c2
		s.onAck("{\"commandId\":\"c2\",\"status\":\"ok\"}");
		assertFalse(s.unacknowledged(T.plusSeconds(200)));
		assertTrue(s.next(T.plusSeconds(200), w).isEmpty());
		assertTrue(s.next(T.plusSeconds(61 + 300), w).isPresent()); // resend
		s.onAck("{\"commandId\":\"c3\",\"status\":\"failed\",\"detail\":\"rate limited\"}");
		assertTrue(s.lastCommandFailed());
		assertEquals("rate limited", s.lastFailure());
	}
}
