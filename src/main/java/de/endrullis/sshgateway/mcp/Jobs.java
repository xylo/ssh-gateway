package de.endrullis.sshgateway.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.val;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs tool calls as jobs, so that the gateway can answer early with a job id when a call takes longer than the
 * client's (fixed) tool timeout allows, e.g. because the user is still reviewing the command. Claude then fetches the
 * state or the result with the job id ({@link #check}). Thread-safe.
 */
public final class Jobs {

	/** State of a job as reported to Claude. */
	public enum State {
		AWAITING_USER("awaiting_user", "waiting for the user's approval, password or answer"),
		RUNNING("running", "being executed on the server"),
		AWAITING_OUTPUT_REVIEW("awaiting_output_review", "the user is reviewing the result before it is passed to you"),
		FINISHED("finished", "finished");

		final String id;
		final String explanation;

		State(String id, String explanation) {
			this.id = id;
			this.explanation = explanation;
		}

		@Override
		public String toString() {
			return id + " (" + explanation + ")";
		}
	}

	/** Finished jobs whose result is not fetched within this time are discarded. */
	static final Duration KEEP_FINISHED = Duration.ofHours(1);

	/** The job executed by the current thread (bound while a job's tool handler runs). */
	private static final ScopedValue<Job> CURRENT = ScopedValue.newInstance();

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final class Job {
		final String id;
		final String tool;
		final String summary;
		final Instant start = Instant.now();
		final CompletableFuture<ToolResult> result = new CompletableFuture<>();
		volatile State state = State.RUNNING;
		volatile Instant finishedAt;
		volatile Thread thread;
		private Runnable canceller;
		private boolean cancelRequested;

		Job(String id, String tool, String summary) {
			this.id = id;
			this.tool = tool;
			this.summary = summary;
		}

		/**
		 * Sets how the job is cancelled in its current phase (null: by interrupting its thread, which closes an
		 * open dialog). If a cancellation was already requested, the canceller runs immediately.
		 */
		void setCanceller(Runnable c) {
			boolean runNow;
			synchronized (this) {
				canceller = c;
				runNow = c != null && cancelRequested;
			}
			if (runNow) c.run();
		}

		/**
		 * @return false if the cancellation was already requested before
		 */
		boolean cancel() {
			Runnable c;
			synchronized (this) {
				if (cancelRequested) return false;
				cancelRequested = true;
				c = canceller;
			}
			if (c != null) c.run();
			else thread.interrupt();
			return true;
		}

		synchronized boolean cancelRequested() {
			return cancelRequested;
		}

		void finish(ToolResult r, Throwable error) {
			finishedAt = Instant.now();
			state = State.FINISHED;
			if (error != null) result.completeExceptionally(error);
			else result.complete(r);
		}
	}

	private final Duration respondAfter;
	private final Map<String, Job> jobs = new ConcurrentHashMap<>();

	/**
	 * @param respondAfter time after which a tool call is answered with a job id if it has not finished yet;
	 *                     zero or negative disables jobs (calls are always answered synchronously)
	 */
	public Jobs(Duration respondAfter) {
		this.respondAfter = respondAfter;
	}

	public Duration respondAfter() {
		return respondAfter;
	}

	public boolean enabled() {
		return respondAfter.isPositive();
	}

	/**
	 * Updates the state of the job executed by the current thread (no-op outside of jobs).
	 */
	public static void setState(State state) {
		if (CURRENT.isBound()) CURRENT.get().state = state;
	}

	/**
	 * Sets how the job executed by the current thread is cancelled in its current phase, e.g. by aborting the running
	 * SSH command (no-op outside of jobs). Reset it to null afterwards; then the job thread is interrupted instead.
	 */
	public static void setCanceller(Runnable canceller) {
		if (CURRENT.isBound()) CURRENT.get().setCanceller(canceller);
	}

	/**
	 * Runs a tool call as a job. Returns its result if it finishes within the response time, otherwise a note
	 * with the job id. If the waiting thread is interrupted (call cancelled by the client), the job is cancelled too.
	 *
	 * @param summary short description of the call shown in status messages (e.g. server and command)
	 */
	public ToolResult run(String tool, String summary, ToolDef.Handler handler, JsonNode args) throws Exception {
		if (!enabled()) return handler.call(args);
		removeExpired();
		val job = new Job(newId(), tool, summary);
		jobs.put(job.id, job);
		job.thread = Thread.ofVirtual().name("job-" + tool).start(() -> {
			try {
				job.finish(ScopedValue.where(CURRENT, job).call(() -> handler.call(args)), null);
			} catch (Throwable e) {
				job.finish(null, e);
			}
		});
		try {
			val r = job.result.get(respondAfter.toMillis(), TimeUnit.MILLISECONDS);
			jobs.remove(job.id);
			return r;
		} catch (TimeoutException e) {
			return ToolResult.ok("The gateway answers early to avoid a tool timeout: this " + tool
					+ " call has not finished yet.\n" + status(job)
					+ "\nCall check_job with job_id \"" + job.id + "\" to wait for and get the result."
					+ " Do NOT repeat the original call.");
		} catch (InterruptedException e) {
			jobs.remove(job.id);
			job.thread.interrupt();
			throw e;
		} catch (ExecutionException e) {
			jobs.remove(job.id);
			throw unwrap(e);
		}
	}

	/**
	 * Waits up to the response time for a job and returns its result (the job is then removed) or its state.
	 */
	public ToolResult check(String id, Duration maxWait) throws Exception {
		val job = id == null ? null : jobs.get(id.trim());
		if (job == null) {
			return ToolResult.error("Unknown job id. The result was already fetched, it expired (results are kept "
					+ KEEP_FINISHED.toMinutes() + " minutes) or the gateway was restarted.");
		}
		try {
			val r = job.result.get(Math.max(0, maxWait.toMillis()), TimeUnit.MILLISECONDS);
			jobs.remove(job.id);
			return new ToolResult("Result of job " + job.id + " (" + job.summary + "):\n" + r.text(), r.isError());
		} catch (TimeoutException e) {
			return ToolResult.ok("The job has not finished yet.\n" + status(job)
					+ "\nCall check_job again with job_id \"" + job.id + "\" to wait for the result.");
		} catch (ExecutionException e) {
			jobs.remove(job.id);
			val cause = e.getCause();
			if (cause instanceof InterruptedException) {
				// only cancel_job interrupts a job, so this is the intended outcome and not an error
				return ToolResult.ok("Job " + job.id + " (" + job.summary + ") was cancelled as requested while it was "
						+ "waiting for the user; the open dialog was closed and the operation was not completed.");
			}
			String msg = cause.getMessage();
			if (msg == null || msg.isBlank()) msg = cause.getClass().getSimpleName();
			System.err.println("Tool error (" + job.tool + ", job " + job.id + "): " + cause);
			cause.printStackTrace(System.err);
			return ToolResult.error("Gateway error in job " + job.id + ": " + msg + " (Check SSH Gateway console for full stack trace)");
		}
	}

	/**
	 * Cancels a job: a running SSH command is aborted, an open dialog is closed (counts as rejected). Then waits up to
	 * {@code maxWait} for the job to end and returns its result like {@link #check}.
	 */
	public ToolResult cancel(String id, Duration maxWait) throws Exception {
		val job = id == null ? null : jobs.get(id.trim());
		if (job == null) return check(id, Duration.ZERO);
		if (job.result.isDone()) {
			return ToolResult.ok("The job has already finished, nothing was cancelled. Get its result with check_job (job_id \""
					+ job.id + "\").");
		}
		val first = job.cancel();
		val r = check(job.id, maxWait);
		return new ToolResult((first ? "Cancellation requested. " : "Cancellation was already requested. ") + r.text(), r.isError());
	}

	/** Whether the job has finished (for tests). */
	boolean isDone(String id) {
		val job = jobs.get(id);
		return job != null && job.result.isDone();
	}

	/** Number of jobs whose result has not been fetched yet (for tests). */
	int size() {
		return jobs.size();
	}

	private static String status(Job job) {
		val elapsed = Duration.between(job.start, Instant.now()).toSeconds();
		return "Job: " + job.summary + "\nState: " + job.state + (job.cancelRequested() ? ", cancellation requested" : "")
				+ "\nElapsed: " + elapsed + " s";
	}

	private void removeExpired() {
		val limit = Instant.now().minus(KEEP_FINISHED);
		jobs.values().removeIf(j -> j.finishedAt != null && j.finishedAt.isBefore(limit));
	}

	private static String newId() {
		val bytes = new byte[16];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static Exception unwrap(ExecutionException e) {
		val cause = e.getCause();
		if (cause instanceof Exception ex) return ex;
		if (cause instanceof Error err) throw err;
		return e;
	}
}
