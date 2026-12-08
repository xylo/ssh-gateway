package de.endrullis.sshgateway.server;

import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunningCommandsTest {

	@Test
	void tracksCommandsUntilTheyAreClosed() {
		val running = new RunningCommands();
		val changes = new AtomicInteger();
		running.addListener(changes::incrementAndGet);

		try (val a = running.start("web", "sleep 10", "wait", 60, null)) {
			try (val b = running.start("db", "pg_dump x", null, 120, null)) {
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
		val handle = running.start("web", "ls", null, 60, null);
		running.addListener(changes::incrementAndGet);
		handle.close();
		handle.close();
		assertEquals(1, changes.get());
	}

	@Test
	void cancelRunsTheCancellerOnce() {
		val running = new RunningCommands();
		val cancels = new AtomicInteger();
		try (val h = running.start("web", "sleep 100", null, 60, cancels::incrementAndGet);
			 val h2 = running.start("web", "ls", null, 60, null)) {
			val id = running.list().getFirst().id();
			assertTrue(running.list().getFirst().cancellable());
			assertFalse(running.list().getFirst().cancelRequested());

			assertTrue(running.cancel(id));
			assertTrue(running.list().getFirst().cancelRequested());
			assertFalse(running.cancel(id), "already cancelled");
			assertEquals(1, cancels.get());

			// commands without canceller and unknown ids cannot be cancelled
			assertFalse(running.list().get(1).cancellable());
			assertFalse(running.cancel(running.list().get(1).id()));
			assertFalse(running.cancel(4711));
		}
	}
}
