package de.endrullis.sshgateway.server;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps track of the SSH commands that are currently being executed, so that the user can look them up
 * (e.g. via the tray icon) when a command takes unusually long. Thread-safe.
 */
public final class RunningCommands {
	/**
	 * A command currently being executed.
	 *
	 * @param id             unique id (in order of start)
	 * @param server         name of the target server
	 * @param command        the shell command
	 * @param description    Claude's description of the command, or null
	 * @param start          when the execution started
	 * @param timeoutSeconds timeout after which the command is aborted
	 */
	public record Running(long id, String server, String command, String description, Instant start, int timeoutSeconds) {
		public Duration elapsed() {
			return Duration.between(start, Instant.now());
		}
	}

	/** Handle returned by {@link #start}; closing it removes the command from the list. */
	public interface Handle extends AutoCloseable {
		@Override
		void close();
	}

	private final AtomicLong nextId = new AtomicLong(1);
	private final List<Running> running = new CopyOnWriteArrayList<>();
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

	/**
	 * Registers a command as running. Use with try-with-resources around the execution.
	 */
	public Handle start(String server, String command, String description, int timeoutSeconds) {
		var entry = new Running(nextId.getAndIncrement(), server, command, description, Instant.now(), timeoutSeconds);
		running.add(entry);
		fireChanged();
		return () -> {
			if (running.remove(entry)) fireChanged();
		};
	}

	/**
	 * @return the currently running commands, oldest first
	 */
	public List<Running> list() {
		return List.copyOf(running);
	}

	/**
	 * Adds a listener that is called (in the thread that started or finished a command) whenever the list changes.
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
