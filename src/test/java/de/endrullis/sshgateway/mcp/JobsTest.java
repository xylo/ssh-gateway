package de.endrullis.sshgateway.mcp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class JobsTest {
	private static final Pattern JOB_ID = Pattern.compile("job_id \"([^\"]+)\"");

	static String jobId(ToolResult early) {
		var m = JOB_ID.matcher(early.text());
		assertTrue(m.find(), early.text());
		return m.group(1);
	}

	@Test
	void fastCallIsAnsweredDirectly() throws Exception {
		var jobs = new Jobs(Duration.ofSeconds(10));
		ToolResult r = jobs.run("run_command", "run_command: ls", a -> ToolResult.ok("done"), null);
		assertEquals("done", r.text());
		assertEquals(0, jobs.size());
	}

	@Test
	void slowCallIsAnsweredWithJobIdAndResultCanBeFetchedOnce() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(100));
		var release = new CountDownLatch(1);
		ToolResult early = jobs.run("run_command", "run_command on web: sleep 100", a -> {
			Jobs.setState(Jobs.State.AWAITING_USER);
			release.await();
			Jobs.setState(Jobs.State.RUNNING);
			return ToolResult.error("exit code 1");
		}, null);
		assertFalse(early.isError());
		assertTrue(early.text().contains("awaiting_user"), early.text());
		assertTrue(early.text().contains("run_command on web: sleep 100"), early.text());
		String id = jobId(early);
		assertTrue(id.length() >= 20, "job ids must not be guessable: " + id);

		// still waiting for the user
		ToolResult status = jobs.check(id, Duration.ofMillis(50));
		assertFalse(status.isError());
		assertTrue(status.text().contains("has not finished yet"), status.text());
		assertTrue(status.text().contains("awaiting_user"), status.text());

		release.countDown();
		ToolResult result = jobs.check(id, Duration.ofSeconds(10));
		assertTrue(result.isError(), "the error flag of the tool result is kept");
		assertTrue(result.text().contains("exit code 1"), result.text());
		assertEquals(0, jobs.size());

		// a result is returned only once
		assertTrue(jobs.check(id, Duration.ZERO).isError());
	}

	@Test
	void unknownJobIdIsAnError() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(100));
		ToolResult r = jobs.check("does-not-exist", Duration.ZERO);
		assertTrue(r.isError());
		assertTrue(r.text().contains("Unknown job id"), r.text());
	}

	@Test
	void exceptionOfJobIsReportedAsGatewayError() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(50));
		var release = new CountDownLatch(1);
		String id = jobId(jobs.run("read_file", "read_file: /x", a -> {
			release.await();
			throw new IOException("connection lost");
		}, null));
		release.countDown();
		ToolResult r = jobs.check(id, Duration.ofSeconds(10));
		assertTrue(r.isError());
		assertTrue(r.text().contains("connection lost"), r.text());
	}

	@Test
	void exceptionOfFastCallIsThrownAsBefore() {
		var jobs = new Jobs(Duration.ofSeconds(10));
		assertThrows(IOException.class, () -> jobs.run("read_file", "read_file: /x", a -> {
			throw new IOException("connection lost");
		}, null));
	}

	@Test
	void disabledJobsCallTheHandlerDirectly() throws Exception {
		var jobs = new Jobs(Duration.ZERO);
		assertFalse(jobs.enabled());
		Thread caller = Thread.currentThread();
		ToolResult r = jobs.run("run_command", "x", a -> ToolResult.ok(Thread.currentThread() == caller ? "same thread" : "other"), null);
		assertEquals("same thread", r.text());
	}

	@Test
	void cancelClosesAWaitingDialogByInterruptingTheJob() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(50));
		String id = jobId(jobs.run("run_command", "run_command: ls", a -> {
			Jobs.setState(Jobs.State.AWAITING_USER);
			Thread.sleep(60_000); // stands for an open approval dialog
			return ToolResult.ok("approved");
		}, null));
		ToolResult r = jobs.cancel(id, Duration.ofSeconds(10));
		assertFalse(r.isError(), "a requested cancellation is not an error");
		assertTrue(r.text().startsWith("Cancellation requested."), r.text());
		assertTrue(r.text().contains("was cancelled as requested"), r.text());
		assertEquals(0, jobs.size());
		assertTrue(jobs.cancel(id, Duration.ZERO).text().contains("Unknown job id"));
	}

	@Test
	void cancelUsesTheCancellerOfTheCurrentPhase() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(50));
		var aborted = new CountDownLatch(1);
		var cancellerCalls = new java.util.concurrent.atomic.AtomicInteger();
		String id = jobId(jobs.run("run_command", "run_command: sleep 100", a -> {
			Jobs.setCanceller(() -> {
				cancellerCalls.incrementAndGet();
				aborted.countDown();
			});
			try {
				aborted.await(); // stands for the running SSH command
			} finally {
				Jobs.setCanceller(null);
			}
			return ToolResult.ok("[CANCELLED] partial output");
		}, null));
		ToolResult r = jobs.cancel(id, Duration.ofSeconds(10));
		assertFalse(r.isError(), r.text());
		assertTrue(r.text().contains("partial output"), r.text());
		assertEquals(1, cancellerCalls.get());
	}

	@Test
	void cancelOfAFinishedJobKeepsTheResult() throws Exception {
		var jobs = new Jobs(Duration.ofMillis(50));
		var release = new CountDownLatch(1);
		String id = jobId(jobs.run("run_command", "run_command: ls", a -> {
			release.await();
			return ToolResult.ok("file list");
		}, null));
		release.countDown();
		// wait until the job has finished
		for (int i = 0; i < 1000 && !jobs.isDone(id); i++) {
			Thread.sleep(10);
		}
		assertTrue(jobs.isDone(id));
		assertTrue(jobs.cancel(id, Duration.ZERO).text().contains("already finished"));
		assertTrue(jobs.check(id, Duration.ZERO).text().contains("file list"));
	}

	@Test
	void interruptingTheCallerCancelsTheJob() throws Exception {
		var jobs = new Jobs(Duration.ofSeconds(10));
		var started = new CountDownLatch(1);
		var interrupted = new CountDownLatch(1);
		Thread caller = Thread.ofVirtual().start(() -> {
			try {
				jobs.run("ask_user", "ask_user", a -> {
					started.countDown();
					try {
						Thread.sleep(60_000);
					} catch (InterruptedException e) {
						interrupted.countDown();
						throw e;
					}
					return ToolResult.ok("answer");
				}, null);
			} catch (Exception ignored) {
			}
		});
		started.await();
		caller.interrupt();
		assertTrue(interrupted.await(10, java.util.concurrent.TimeUnit.SECONDS), "job thread was not interrupted");
		caller.join();
		assertEquals(0, jobs.size());
	}
}
