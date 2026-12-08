package de.endrullis.sshgateway.ssh;

/**
 * @param timedOut  the command was aborted because it exceeded the timeout
 * @param cancelled the command was aborted by the user (see {@link ExecControl})
 */
public record ExecResult(int exitCode, String stdout, String stderr,
												 boolean stdoutTruncated, boolean stderrTruncated, boolean timedOut, boolean cancelled) {

	public ExecResult(int exitCode, String stdout, String stderr,
					  boolean stdoutTruncated, boolean stderrTruncated, boolean timedOut) {
		this(exitCode, stdout, stderr, stdoutTruncated, stderrTruncated, timedOut, false);
	}
}
