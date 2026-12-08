package de.endrullis.sshgateway.ssh;

/**
 * Allows cancelling a command execution from another thread (e.g. by the user via the UI),
 * see {@link SshConnection#exec(String, int, byte[], ExecControl)}. Thread-safe.
 */
public final class ExecControl {
	private boolean cancelled;
	private Runnable canceller;

	/**
	 * Requests the cancellation. Has an effect only once; a cancellation requested before the execution
	 * has started is applied as soon as it starts.
	 */
	public void cancel() {
		Runnable c;
		synchronized (this) {
			if (cancelled) return;
			cancelled = true;
			c = canceller;
		}
		if (c != null) c.run();
	}

	public synchronized boolean isCancelled() {
		return cancelled;
	}

	/**
	 * Sets the action that aborts the running execution (or null when the execution has finished).
	 * Runs it immediately if the cancellation has already been requested.
	 */
	void setCanceller(Runnable canceller) {
		boolean runNow;
		synchronized (this) {
			this.canceller = canceller;
			runNow = cancelled && canceller != null;
		}
		if (runNow) canceller.run();
	}
}
