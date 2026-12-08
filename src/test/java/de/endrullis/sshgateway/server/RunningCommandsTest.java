package de.endrullis.sshgateway.server;

import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunningCommandsTest {

	@Test
	void tracksCommandsUntilTheyAreClosed() {
		val running = new RunningCommands();
		val changes = new AtomicInteger();
		running.addListener(changes::incrementAndGet);

		try (val a = running.start("web", "sleep 10", "wait", 60)) {
			try (val b = running.start("db", "pg_dump x", null, 120)) {
				assertEquals(2, running.list().size());
				assertEquals("sleep 10", running.list().getFirst().command());
				assertEquals("pg_dump x", running.list().get(1).command());
			}
			assertEquals(1, running.list().size());
			assertEquals("web", running.list().getFirst().server());
		}
		assertTrue(running.list().isEmpty());
		assertEquals(4, changes.get());
	}

	@Test
	void closingTwiceNotifiesOnlyOnce() {
		val running = new RunningCommands();
		val changes = new AtomicInteger();
		val handle = running.start("web", "ls", null, 60);
		running.addListener(changes::incrementAndGet);
		handle.close();
		handle.close();
		assertEquals(1, changes.get());
	}
}
