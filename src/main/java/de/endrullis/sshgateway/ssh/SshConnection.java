package de.endrullis.sshgateway.ssh;

import de.endrullis.sshgateway.config.ServerConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.ConnectionException;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.connection.channel.direct.Signal;
import net.schmizz.sshj.sftp.FileAttributes;
import net.schmizz.sshj.sftp.OpenMode;
import net.schmizz.sshj.sftp.RemoteFile;
import net.schmizz.sshj.sftp.RemoteResourceInfo;
import net.schmizz.sshj.sftp.SFTPClient;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thin sshj wrapper: commands and SFTP. (Re)connects on demand.
 */
public class SshConnection implements AutoCloseable {

	/**
	 * A directory entry.
	 */
	public record Entry(String name, boolean directory, long size, long mtimeEpochSeconds) {
	}

	/**
	 * Result of a permission check for the SSH user.
	 */
	public enum Access {OK, NOT_FOUND, DENIED}

	/**
	 * Kind of file operation whose permissions are checked.
	 */
	public enum AccessMode {READ_FILE, LIST_DIR, WRITE_FILE}

	private record Captured(byte[] bytes, boolean truncated) {
		static final Captured EMPTY = new Captured(new byte[0], false);
	}

	private record RawExec(int exitCode, Captured stdout, Captured stderr, boolean timedOut, boolean cancelled) {
		String stderrText() {
			return new String(stderr.bytes(), StandardCharsets.UTF_8).trim();
		}
	}

	private final ServerConfig cfg;
	private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
	private SSHClient client;

	public SshConnection(ServerConfig cfg) {
		this.cfg = cfg;
	}

	public ServerConfig config() {
		return cfg;
	}

	private synchronized SSHClient client() throws IOException {
		if (client != null && client.isConnected() && client.isAuthenticated()) return client;
		if (client != null) {
			try {
				client.close();
			} catch (IOException ignored) {
			}
		}
		SSHClient c = new SSHClient();
		try {
			if (cfg.knownHostsFile() != null && !cfg.knownHostsFile().isBlank())
				c.loadKnownHosts(new File(cfg.knownHostsFile()));
			else c.loadKnownHosts();
			c.setConnectTimeout(15_000);
			try {
				c.connect(cfg.host(), cfg.port());
			} catch (UnknownHostException e) {
				throw new IOException("Cannot resolve host '" + cfg.host() + "' for server '" + cfg.name() + "'. Please check hostname in config.json.", e);
			} catch (ConnectException e) {
				throw new IOException("Connection refused for server '" + cfg.name() + "' (" + cfg.host() + ":" + cfg.port() + ").", e);
			} catch (IOException e) {
				throw new IOException("SSH connection failed for server '" + cfg.name() + "' (" + cfg.host() + ":" + cfg.port() + "): " + e.getMessage(), e);
			}
			c.getConnection().getKeepAlive().setKeepAliveInterval(30);
			try {
				authenticate(c);
			} catch (IOException e) {
				throw new IOException("SSH authentication failed for server '" + cfg.name() + "' (user '" + cfg.user() + "'): " + e.getMessage(), e);
			}
		} catch (IOException | RuntimeException e) {
			try {
				c.close();
			} catch (IOException ignored) {
			}
			throw e;
		}
		client = c;
		return c;
	}

	private void authenticate(SSHClient c) throws IOException {
		String serverSuffix = cfg.name() != null ? "_" + cfg.name().toUpperCase().replaceAll("[^A-Z0-9]", "_") : "";
		String passphrase = System.getenv("SSHGW_KEY_PASSPHRASE" + serverSuffix);
		if (passphrase == null) passphrase = System.getenv("SSHGW_KEY_PASSPHRASE");
		String password = System.getenv("SSHGW_PASSWORD" + serverSuffix);
		if (password == null) password = System.getenv("SSHGW_PASSWORD");

		if (cfg.keyFile() != null && !cfg.keyFile().isBlank()) {
			KeyProvider kp = passphrase != null ? c.loadKeys(cfg.keyFile(), passphrase) : c.loadKeys(cfg.keyFile());
			c.authPublickey(cfg.user(), kp);
		} else if (password != null) {
			c.authPassword(cfg.user(), password);
		} else {
			c.authPublickey(cfg.user()); // Default key from ~/.ssh
		}
	}

	// ---------- Commands ----------

	public ExecResult exec(String command, int timeoutSeconds) throws IOException {
		return exec(command, timeoutSeconds, null);
	}

	public ExecResult exec(String command, int timeoutSeconds, byte[] stdin) throws IOException {
		return exec(command, timeoutSeconds, stdin, null);
	}

	/**
	 * @param control allows cancelling the execution from another thread, or null
	 */
	public ExecResult exec(String command, int timeoutSeconds, byte[] stdin, ExecControl control) throws IOException {
		RawExec r = execRaw(command, timeoutSeconds, stdin, cfg.maxOutputBytes(), control);
		return new ExecResult(r.exitCode(),
				new String(r.stdout().bytes(), StandardCharsets.UTF_8), new String(r.stderr().bytes(), StandardCharsets.UTF_8),
				r.stdout().truncated(), r.stderr().truncated(), r.timedOut(), r.cancelled());
	}

	private RawExec execRaw(String command, int timeoutSeconds, byte[] stdin, long maxStdoutBytes) throws IOException {
		return execRaw(command, timeoutSeconds, stdin, maxStdoutBytes, null);
	}

	/**
	 * Like {@link #exec(String, int, byte[], ExecControl)}, but returns stdout as raw bytes (capped at {@code maxStdoutBytes}).
	 */
	private RawExec execRaw(String command, int timeoutSeconds, byte[] stdin, long maxStdoutBytes, ExecControl control) throws IOException {
		SSHClient c = client();
		try (Session session = c.startSession()) {
			long start = System.nanoTime();
			Session.Command cmd = session.exec(command);
			if (control != null) {
				// on cancellation: ask the remote process to terminate (if the server supports signals)
				// and close the channel, which makes join() below return
				control.setCanceller(() -> {
					try {
						cmd.signal(Signal.TERM);
					} catch (Exception ignored) {
					}
					try {
						session.close();
					} catch (Exception ignored) {
					}
				});
			}
			Future<Captured> out = pool.submit(() -> readCapped(cmd.getInputStream(), maxStdoutBytes));
			Future<Captured> err = pool.submit(() -> readCapped(cmd.getErrorStream(), cfg.maxOutputBytes()));
			if (stdin != null) { // always close stdin, even if empty – otherwise e.g. `tee` would wait forever
				pool.submit(() -> {
					try (OutputStream os = cmd.getOutputStream()) {
						os.write(stdin);
						os.flush();
					} catch (IOException ignored) {
					}
				});
			}
			try {
				cmd.join(timeoutSeconds, TimeUnit.SECONDS);
			} catch (ConnectionException ignored) {
				// Timeout, cancellation or connection closed – judged below based on exit/time
			} finally {
				if (control != null) control.setCanceller(null);
			}
			Integer exit = cmd.getExitStatus();
			boolean cancelled = exit == null && control != null && control.isCancelled();
			boolean timedOut = exit == null && !cancelled
					&& (System.nanoTime() - start) >= timeoutSeconds * 1_000_000_000L - 500_000_000L;
			if (timedOut) {
				try {
					session.close();
				} catch (IOException ignored) {
				}
			}
			return new RawExec(exit == null ? -1 : exit, await(out), await(err), timedOut, cancelled);
		}
	}

	private static Captured readCapped(InputStream in, long max) throws IOException {
		ByteArrayOutputStream bo = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		boolean truncated = false;
		int n;
		while ((n = in.read(buf)) != -1) {
			long room = max - bo.size();
			if (room > 0) bo.write(buf, 0, (int) Math.min(room, n));
			if (n > room) truncated = true;
		}
		return new Captured(bo.toByteArray(), truncated);
	}

	private static Captured await(Future<Captured> f) {
		try {
			return f.get(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Captured.EMPTY;
		} catch (ExecutionException | TimeoutException e) {
			return Captured.EMPTY;
		}
	}

	// ---------- SFTP ----------

	public String canonicalize(String path) throws IOException {
		try (SFTPClient sftp = client().newSFTPClient()) {
			return sftp.canonicalize(path);
		}
	}

	public boolean exists(String path) throws IOException {
		try (SFTPClient sftp = client().newSFTPClient()) {
			return sftp.statExistence(path) != null;
		}
	}

	/**
	 * @return null if the file does not exist
	 */
	public byte[] readFileIfExists(String path, long maxBytes) throws IOException {
		try (SFTPClient sftp = client().newSFTPClient()) {
			FileAttributes attrs = sftp.statExistence(path);
			if (attrs == null) return null;
			if (attrs.getSize() > maxBytes) {
				throw new IOException("File too large: " + attrs.getSize() + " bytes (limit " + maxBytes + ")");
			}
			try (RemoteFile rf = sftp.open(path); InputStream in = rf.new RemoteFileInputStream()) {
				return in.readAllBytes();
			}
		}
	}

	public byte[] readFile(String path, long maxBytes) throws IOException {
		byte[] data = readFileIfExists(path, maxBytes);
		if (data == null) throw new IOException("No such file: " + path);
		return data;
	}

	/**
	 * Overwrites the file in place (permissions/owner are preserved).
	 */
	public void writeFile(String path, byte[] content) throws IOException {
		try (SFTPClient sftp = client().newSFTPClient();
				 RemoteFile rf = sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC));
				 OutputStream out = rf.new RemoteFileOutputStream(0)) {
			out.write(content);
		}
	}

	public List<Entry> list(String path) throws IOException {
		try (SFTPClient sftp = client().newSFTPClient()) {
			return sftp.ls(path).stream()
					.map((RemoteResourceInfo i) -> new Entry(i.getName(), i.isDirectory(),
							i.getAttributes().getSize(), i.getAttributes().getMtime()))
					.sorted((x, y) -> x.name().compareToIgnoreCase(y.name()))
					.toList();
		}
	}

	// ---------- Permission check & sudo file operations ----------

	/**
	 * Checks via shell {@code test} whether the SSH user itself may perform the operation.
	 * {@link Access#NOT_FOUND} is only returned if the user can see that the path does not exist
	 * (never for {@link AccessMode#WRITE_FILE}, where a creatable file counts as {@link Access#OK}).
	 */
	public Access checkAccess(String path, AccessMode mode) throws IOException {
		String script = switch (mode) {
			case READ_FILE -> "if [ -e \"$1\" ]; then [ -r \"$1\" ] && exit 0; exit 2; fi; "
					+ "[ -x \"$(dirname -- \"$1\")\" ] && exit 1; exit 2";
			case LIST_DIR -> "if [ -e \"$1\" ]; then [ -r \"$1\" ] && [ -x \"$1\" ] && exit 0; exit 2; fi; "
					+ "[ -x \"$(dirname -- \"$1\")\" ] && exit 1; exit 2";
			case WRITE_FILE -> "if [ -e \"$1\" ]; then [ -w \"$1\" ] && exit 0; exit 2; fi; "
					+ "d=$(dirname -- \"$1\"); [ -w \"$d\" ] && [ -x \"$d\" ] && exit 0; exit 2";
		};
		ExecResult r = exec("sh -c '" + script + "' sh " + shellQuote(path), 15);
		return switch (r.exitCode()) {
			case 0 -> Access.OK;
			case 1 -> Access.NOT_FOUND;
			case 2 -> Access.DENIED;
			default -> throw new IOException("Permission check failed for " + path + ": " + r.stderr().trim());
		};
	}

	/**
	 * Reads a file via {@code sudo -n} (sudo must already be unlocked).
	 *
	 * @return null if the file does not exist
	 */
	public byte[] sudoReadFileIfExists(String path, long maxBytes) throws IOException {
		RawExec r = execRaw("sudo -n sh -c '[ -e \"$1\" ] || exit 3; exec head -c " + (maxBytes + 1) + " -- \"$1\"' sh "
				+ shellQuote(path), cfg.defaultTimeoutSeconds(), null, maxBytes + 1);
		if (r.exitCode() == 3) return null;
		if (r.exitCode() != 0) throw new IOException("sudo read of " + path + " failed: " + r.stderrText());
		if (r.stdout().bytes().length > maxBytes) {
			throw new IOException("File too large: more than " + maxBytes + " bytes (limit " + maxBytes + ")");
		}
		return r.stdout().bytes();
	}

	public byte[] sudoReadFile(String path, long maxBytes) throws IOException {
		byte[] data = sudoReadFileIfExists(path, maxBytes);
		if (data == null) throw new IOException("No such file: " + path);
		return data;
	}

	public boolean sudoExists(String path) throws IOException {
		ExecResult r = exec("sudo -n sh -c '[ -e \"$1\" ] && exit 0; exit 3' sh " + shellQuote(path), 15);
		if (r.exitCode() == 0) return true;
		if (r.exitCode() == 3) return false;
		throw new IOException("sudo existence check of " + path + " failed: " + r.stderr().trim());
	}

	/**
	 * Overwrites the file in place via {@code sudo -n tee} (permissions/owner of existing files are preserved).
	 */
	public void sudoWriteFile(String path, byte[] content) throws IOException {
		ExecResult r = exec("sudo -n tee -- " + shellQuote(path) + " > /dev/null", cfg.defaultTimeoutSeconds(), content);
		if (r.exitCode() != 0) throw new IOException("sudo write of " + path + " failed: " + r.stderr().trim());
	}

	public List<Entry> sudoList(String path) throws IOException {
		RawExec r = execRaw("sudo -n find -H " + shellQuote(path) + " -mindepth 1 -maxdepth 1 -printf '%y\\t%s\\t%T@\\t%f\\0'",
				cfg.defaultTimeoutSeconds(), null, cfg.maxOutputBytes());
		if (r.exitCode() != 0) throw new IOException("sudo listing of " + path + " failed: " + r.stderrText());
		if (r.stdout().truncated()) throw new IOException("Directory listing too large (limit " + cfg.maxOutputBytes() + " bytes)");
		List<Entry> entries = new ArrayList<>();
		for (String rec : new String(r.stdout().bytes(), StandardCharsets.UTF_8).split("\0")) {
			String[] f = rec.split("\t", 4);
			if (f.length < 4) continue;
			int dot = f[2].indexOf('.');
			entries.add(new Entry(f[3], f[0].equals("d"), Long.parseLong(f[1]),
					Long.parseLong(dot < 0 ? f[2] : f[2].substring(0, dot))));
		}
		entries.sort((x, y) -> x.name().compareToIgnoreCase(y.name()));
		return entries;
	}

	static String shellQuote(String s) {
		return "'" + s.replace("'", "'\\''") + "'";
	}

	@Override
	public synchronized void close() {
		pool.shutdownNow();
		if (client != null) {
			try {
				client.close();
			} catch (IOException ignored) {
			}
		}
	}
}
