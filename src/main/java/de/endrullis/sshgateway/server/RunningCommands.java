package de.endrullis.sshgateway.server;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps track of the SSH commands that are currently being executed, so that the user can look them up
 * (e.g. via the tray icon) when a command takes unusually long, and cancel them if necessary. Thread-safe.
 */
public final class RunningCommands {
	/**
	 * A command currently being executed (snapshot).
	 *
	 * @param id              unique id (in order of start)
	 * @param server          name of the target server
	 * @param command         the shell command
	 * @param description     Claude's description of the command, or null
	 * @param start           when the execution started
	 * @param timeoutSeconds  timeout after which the command is aborted
	 * @param cancellable     the command can be cancelled via {@link #cancel(long)}
	 * @param cancelRequested the user has requested to cancel the command
	 */
	public record Running(long id, String server, String command, String description, Instant start, int timeoutSeconds,
						  boolean cancellable, boolean cancelRequested) {
		public Duration elapsed() {
			return Duration.between(start, Instant.now());
		}
	}

	/** Handle returned by {@link #start}; closing it removes the command from the list. */
	public interface Handle extends AutoCloseable {
		/** Id of the command (see {@link #cancel(long)}). */
		long id();

		@Override
		void close();
	}

	private record Entry(long id, String server, String command, String description, Instant start, int timeoutSeconds,
						 Runnable canceller, AtomicBoolean cancelRequested) {
		Running snapshot() {
			return new Running(id, server, command, description, start, timeoutSeconds, canceller != null, cancelRequested.get());
		}
	}

	private final AtomicLong nextId = new AtomicLong(1);
	private final List<Entry> running = new CopyOnWriteArrayList<>();
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

	/**
	 * Registers a command as running. Use with try-with-resources around the execution.
	 *
	 * @param canceller aborts the execution when the user cancels the command (called at most once), or null
	 *                  if the command cannot be cancelled
	 */
	public Handle start(String server, String command, String description, int timeoutSeconds, Runnable canceller) {
		var entry = new Entry(nextId.getAndIncrement(), server, command, description, Instant.now(), timeoutSeconds,
				canceller, new AtomicBoolean());
		running.add(entry);
		fireChanged();
		return new Handle() {
			@Override
			public long id() {
				return entry.id();
			}

			@Override
			public void close() {
				if (running.remove(entry)) fireChanged();
			}
		};
	}

	/**
	 * @return the currently running commands, oldest first
	 */
	public List<Running> list() {
		return running.stream().map(Entry::snapshot).toList();
	}

	/**
	 * Cancels a running command.
	 *
	 * @return false if the command is no longer running, cannot be cancelled or was already cancelled
	 */
	public boolean cancel(long id) {
		for (Entry e : running) {
			if (e.id() == id) {
				if (e.canceller() == null || !e.cancelRequested().compareAndSet(false, true)) return false;
				fireChanged();
				e.canceller().run();
				return true;
			}
		}
		return false;
	}

	/**
	 * Adds a listener that is called (in the thread that changed the list) whenever the list changes.
	 */
	public void addListener(Runnable listener) {
		listeners.add(listener);
	}

	public void removeListener(Runnable listener) {
		listeners.remove(listener);
	}

	private void fireChanged() {
		for (Runnable l : listeners) {
			try {
				l.run();
			} catch (RuntimeException e) {
				System.err.println("RunningCommands listener failed: " + e);
			}
		}
	}
}
