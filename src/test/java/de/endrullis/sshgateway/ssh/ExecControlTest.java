package de.endrullis.sshgateway.ssh;

import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecControlTest {

	@Test
	void cancelRunsTheCancellerOnce() {
		val control = new ExecControl();
		val runs = new AtomicInteger();
		control.setCanceller(runs::incrementAndGet);
		control.cancel();
		control.cancel();
		assertTrue(control.isCancelled());
		assertEquals(1, runs.get());
	}

	@Test
	void cancelBeforeStartIsAppliedWhenTheExecutionStarts() {
		val control = new ExecControl();
		val runs = new AtomicInteger();
		control.cancel();
		assertEquals(0, runs.get());
		control.setCanceller(runs::incrementAndGet);
		assertEquals(1, runs.get());
	}

	@Test
	void cancelAfterTheExecutionHasFinishedDoesNothing() {
		val control = new ExecControl();
		val runs = new AtomicInteger();
		control.setCanceller(runs::incrementAndGet);
		control.setCanceller(null);
		control.cancel();
		assertEquals(0, runs.get());
	}
}
