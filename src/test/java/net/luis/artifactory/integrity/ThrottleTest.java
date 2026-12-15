package net.luis.artifactory.integrity;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ThrottleTest {
	
	@Test
	void sleepsUntilTheRateAllowsTheReadBytes() throws InterruptedException {
		long[] now = { 0 };
		List<Long> sleeps = new ArrayList<>();
		Throttle throttle = new Throttle(1000, () -> now[0], millis -> {
			sleeps.add(millis);
			now[0] += millis * 1_000_000L;
		});
		throttle.acquire(500);
		assertEquals(List.of(500L), sleeps, "500 bytes at 1000 bytes per second take half a second");
		now[0] += 2_000_000_000L;
		throttle.acquire(1000);
		assertEquals(1, sleeps.size(), "a pause is made up by reading faster afterwards");
		throttle.acquire(2000);
		assertEquals(List.of(500L, 1000L), sleeps);
		assertEquals(3500, throttle.bytes());
	}
	
	@Test
	void doesNotSleepWithoutALimit() throws InterruptedException {
		Throttle throttle = new Throttle(0, () -> 0, _ -> fail("no limit, no sleep"));
		throttle.acquire(Long.MAX_VALUE / 2);
		assertEquals(Long.MAX_VALUE / 2, throttle.bytes());
	}
}
