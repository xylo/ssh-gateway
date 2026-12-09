package de.endrullis.sshgateway.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.endrullis.sshgateway.config.ServerConfig;
import de.endrullis.sshgateway.redaction.Redactor;
import de.endrullis.sshgateway.review.ReviewService;
import de.endrullis.sshgateway.review.ReviewService.CommandDecision;
import de.endrullis.sshgateway.review.ReviewService.CommandRequest;
import de.endrullis.sshgateway.review.ReviewService.EditRequest;
import de.endrullis.sshgateway.review.ReviewService.ElevationRequest;
import de.endrullis.sshgateway.review.ReviewService.OutputRequest;
import de.endrullis.sshgateway.server.RunningCommands;
import de.endrullis.sshgateway.server.ServerContext;
import de.endrullis.sshgateway.ssh.ExecControl;
import de.endrullis.sshgateway.ssh.ExecResult;
import de.endrullis.sshgateway.ssh.SshConnection;
import de.endrullis.sshgateway.ssh.SshConnection.Access;
import de.endrullis.sshgateway.ssh.SshConnection.AccessMode;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import lombok.val;

/**
 * The tools that Claude sees. Supports multi-server environments.
 * Every action goes through a blocklist, approval, and output review.
 */
public final class GatewayTools {

	public static final String INSTRUCTIONS = """
			This server is a gateway to remote Linux servers. A human reviews everything you do:
			- Specify the target 'server' parameter when executing commands or accessing files.
			- Every command must be approved by the user; it may be rejected (you will get the reason). Do not retry rejected commands unchanged.
			- Command output and file contents are reviewed by the user first. Sensitive parts are replaced by the placeholder \
			'*** SENSIBLE INFORMATION ***'. Never write this placeholder into files and never guess the hidden values.
			- File changes are shown to the user as a diff and may be rejected.
			- Some paths (secrets, keys, .env files) are blocked entirely.
			- Prefer read-only commands to investigate before changing anything. Use the ask_user tool if requirements are unclear.
			- If a call takes long (e.g. the user is still reviewing it), you get a job id instead of the result. Then call check_job with it (repeatedly) until you get the result, or cancel_job if it is no longer needed; never repeat the original call.
			- Relative paths are relative to the SSH user's home directory on the target server.
			""";

	private static final String DENIED_MSG = "Access to this path is blocked by the gateway's deny list.";
	private static final String PLACEHOLDER_MSG = "The text contains the redaction placeholder '" + Redactor.REPLACEMENT
			+ "'. Redacted values cannot be written back. Choose old_string/new_string/content without redacted parts.";
	private static final Pattern SUDO_PATTERN = Pattern.compile("\\bsudo\\b");
	/** How long cancel_job waits for the cancelled job to end. */
	private static final Duration CANCEL_WAIT = Duration.ofSeconds(10);

	private final Map<String, ServerContext> serverContexts;
	private final String defaultServer;
	private final ReviewService review;
	private final RunningCommands runningCommands;
	private final Jobs jobs;

	public GatewayTools(Map<String, ServerContext> serverContexts, String defaultServer, ReviewService review) {
		this(serverContexts, defaultServer, review, new RunningCommands());
	}

	/**
	 * Creates the tools without jobs (every call is answered synchronously).
	 *
	 * @param runningCommands registry in which executed commands are tracked while they are running
	 */
	public GatewayTools(Map<String, ServerContext> serverContexts, String defaultServer, ReviewService review,
						RunningCommands runningCommands) {
		this(serverContexts, defaultServer, review, runningCommands, Duration.ZERO);
	}

	/**
	 * @param runningCommands registry in which executed commands are tracked while they are running
	 * @param respondAfter    time after which a tool call that has not finished yet is answered with a job id
	 *                        (see {@link Jobs}); zero disables this
	 */
	public GatewayTools(Map<String, ServerContext> serverContexts, String defaultServer, ReviewService review,
						RunningCommands runningCommands, Duration respondAfter) {
		if (serverContexts == null || serverContexts.isEmpty()) {
			throw new IllegalArgumentException("GatewayTools requires at least one server context.");
		}
		this.serverContexts = Collections.unmodifiableMap(new LinkedHashMap<>(serverContexts));
		this.defaultServer = defaultServer != null && this.serverContexts.containsKey(defaultServer)
				? defaultServer
				: (this.serverContexts.size() == 1 ? this.serverContexts.keySet().iterator().next() : null);
		this.jobs = new Jobs(respondAfter);
		// reports to the jobs whether they are waiting for the user
		this.review = jobs.enabled() ? new JobStateReviewService(review) : review;
		this.runningCommands = runningCommands;
	}

	public static String buildInstructions(Map<String, ServerConfig> servers, String defaultServer) {
		StringBuilder sb = new StringBuilder();
		sb.append("This server is a gateway to ").append(servers.size() == 1 ? "one remote Linux server" : servers.size() + " remote Linux servers").append(":\n");
		for (var entry : servers.entrySet()) {
			var s = entry.getValue();
			sb.append("- ").append(entry.getKey()).append(": ").append(s.user()).append("@").append(s.host()).append(":").append(s.port());
			if (entry.getKey().equals(defaultServer)) {
				sb.append(" [default]");
			}
			sb.append("\n");
		}
		sb.append("""
				A human reviews everything you do:
				- Specify the target 'server' parameter when running commands or accessing files.
				- Every command must be approved by the user; it may be rejected (you will get the reason). Do not retry rejected commands unchanged.
				- Command output and file contents are reviewed by the user first. Sensitive parts are replaced by the placeholder '*** SENSIBLE INFORMATION ***'. Never write this placeholder into files and never guess the hidden values.
				- File changes are shown to the user as a diff and may be rejected.
				- Some paths (secrets, keys, .env files) are blocked entirely.
				- Prefer read-only commands to investigate before changing anything. Use the ask_user tool if requirements are unclear.
				- If a call takes long (e.g. the user is still reviewing it), you get a job id instead of the result. Then call check_job with it (repeatedly) until you get the result, or cancel_job if it is no longer needed; never repeat the original call.
				- Relative paths are relative to the SSH user's home directory on the target server.
				""");
		return sb.toString();
	}

	public List<ToolDef> definitions() {
		String serverListDesc = String.join(", ", serverContexts.keySet());
		boolean serverParamRequired = serverContexts.size() > 1 && defaultServer == null;
		String serverPropDesc = "Target server name (" + serverListDesc + ")"
				+ (defaultServer != null ? ". Default: '" + defaultServer + "'" : "");

		List<ToolDef> defs = new ArrayList<>();
		defs.add(new ToolDef("run_command",
				"Run a shell command on the remote server. The user must approve every command and reviews its output before you see it.",
				schema(
						prop("server", "string", serverPropDesc, serverParamRequired),
						prop("command", "string", "The shell command to run", true),
						prop("description", "string", "One sentence explaining to the user why this command is needed", false),
						prop("timeout_seconds", "integer", "Timeout in seconds (max 3600)", false)),
				asJob("run_command", "command", this::runCommand)));

		defs.add(new ToolDef("read_file",
				"Read a text file from the remote server. The user reviews (and may redact) the content before you receive it.",
				schema(
						prop("server", "string", serverPropDesc, serverParamRequired),
						prop("path", "string", "Absolute path or path relative to the home directory", true)),
				asJob("read_file", "path", this::readFile)));

		defs.add(new ToolDef("edit_file",
				"Replace exact text in a remote file. The user sees a diff and must approve. old_string must match exactly once unless replace_all is true.",
				schema(
						prop("server", "string", serverPropDesc, serverParamRequired),
						prop("path", "string", "File path", true),
						prop("old_string", "string", "Exact text to replace (must not contain redacted placeholders)", true),
						prop("new_string", "string", "Replacement text", true),
						prop("replace_all", "boolean", "Replace all occurrences (default false)", false)),
				asJob("edit_file", "path", this::editFile)));

		defs.add(new ToolDef("write_file",
				"Create or completely overwrite a remote text file. The user sees a diff and must approve. Prefer edit_file for small changes.",
				schema(
						prop("server", "string", serverPropDesc, serverParamRequired),
						prop("path", "string", "File path", true),
						prop("content", "string", "Complete new file content", true)),
				asJob("write_file", "path", this::writeFile)));

		defs.add(new ToolDef("list_dir",
				"List a remote directory. The user reviews the listing before you receive it.",
				schema(
						prop("server", "string", serverPropDesc, serverParamRequired),
						prop("path", "string", "Directory path (default: home directory)", false)),
				asJob("list_dir", "path", this::listDir)));

		defs.add(new ToolDef("list_servers",
				"List all configured remote servers available through this gateway.",
				schema(),
				this::listServers));

		defs.add(new ToolDef("ask_user",
				"Ask the user a clarifying question in a dialog and wait for the answer.",
				schema(prop("question", "string", "The question", true)),
				asJob("ask_user", "question", this::askUser)));

		if (jobs.enabled()) {
			defs.add(new ToolDef("check_job",
					"Get the state or the result of a call that the gateway answered early with a job id (because it took long, "
							+ "e.g. while the user was reviewing it). Waits a while for the job to finish. Each result is returned only once.",
					schema(prop("job_id", "string", "The job id from the gateway's early answer", true)),
					this::checkJob));
			defs.add(new ToolDef("cancel_job",
					"Cancel a job (by the job id from the gateway's early answer) that is no longer needed or takes too long: "
							+ "a running command is aborted, an open approval or review dialog is closed. "
							+ "Returns the job's result if it ends within a few seconds, otherwise use check_job.",
					schema(prop("job_id", "string", "The job id from the gateway's early answer", true)),
					this::cancelJob));
		}

		return List.copyOf(defs);
	}

	/**
	 * Lets a tool call be answered early with a job id when it takes long (see {@link Jobs}).
	 *
	 * @param summaryField argument that describes the call in status messages (e.g. the command)
	 */
	private ToolDef.Handler asJob(String tool, String summaryField, ToolDef.Handler handler) {
		return a -> {
			String server = a != null && a.hasNonNull("server") ? a.get("server").asText().trim() : defaultServer;
			String detail = a != null && a.hasNonNull(summaryField) ? shorten(a.get(summaryField).asText()) : "";
			String summary = tool + (tool.equals("ask_user") || server == null || server.isEmpty() ? "" : " on " + server)
					+ (detail.isEmpty() ? "" : ": " + detail);
			return jobs.run(tool, summary, handler, a);
		};
	}

	// ---------- check_job ----------

	private ToolResult checkJob(JsonNode a) throws Exception {
		return jobs.check(requireString(a, "job_id"), jobs.respondAfter());
	}

	// ---------- cancel_job ----------

	private ToolResult cancelJob(JsonNode a) throws Exception {
		return jobs.cancel(requireString(a, "job_id"), CANCEL_WAIT);
	}

	private ServerContext resolveServer(JsonNode a) {
		String serverName = a != null && a.hasNonNull("server") ? a.get("server").asText().trim() : null;
		if (serverName != null && !serverName.isEmpty()) {
			ServerContext ctx = serverContexts.get(serverName);
			if (ctx == null) {
				throw new IllegalArgumentException("Unknown server '" + serverName + "'. Available servers: "
						+ String.join(", ", serverContexts.keySet()));
			}
			return ctx;
		}
		if (defaultServer != null && serverContexts.containsKey(defaultServer)) {
			return serverContexts.get(defaultServer);
		}
		if (serverContexts.size() == 1) {
			return serverContexts.values().iterator().next();
		}
		throw new IllegalArgumentException("Parameter 'server' is required because multiple servers are configured. Available servers: "
				+ String.join(", ", serverContexts.keySet()));
	}

	// ---------- list_servers ----------

	private ToolResult listServers(JsonNode a) {
		StringBuilder sb = new StringBuilder("Available servers:\n");
		for (ServerContext ctx : serverContexts.values()) {
			var sc = ctx.config();
			sb.append("- ").append(ctx.name()).append(": ")
					.append(sc.user()).append("@").append(sc.host()).append(":").append(sc.port());
			if (ctx.name().equals(defaultServer)) {
				sb.append(" [default]");
			}
			sb.append("\n");
		}
		return ToolResult.ok(sb.toString().trim());
	}

	// ---------- run_command ----------

	private ToolResult runCommand(JsonNode a) throws Exception {
		ServerContext ctx;
		try {
			ctx = resolveServer(a);
		} catch (IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}

		val command = requireString(a, "command");
		val description = optString(a, "description");
		val timeout = Math.clamp(a.path("timeout_seconds").asInt(ctx.config().defaultTimeoutSeconds()), 1, 3600);

		for (Pattern p : ctx.blockedPatterns()) {
			if (p.matcher(command).find()) {
				ctx.audit().log("COMMAND-BLOCKED", command);
				return ToolResult.error("This command matches a blocking rule of the gateway for server '" + ctx.name() + "' and was not executed.");
			}
		}
		ctx.audit().log("COMMAND-PROPOSED", command);
		val d = review.approveCommand(new CommandRequest(ctx.name(), command, description,
				ctx.risk().analyze(command), ctx.risk().findMatches(command)));
		if (d.action() == CommandDecision.Action.REJECT) {
			ctx.audit().log("COMMAND-REJECTED", command);
			return ToolResult.error("The user rejected this command on " + ctx.name() + ". It was NOT executed." + reasonSuffix(d.reason()));
		}

		if (SUDO_PATTERN.matcher(command).find()) {
			if (!ensureSudoValidated(ctx)) {
				ctx.audit().log("SUDO-ABORTED", command);
				return ToolResult.error("Sudo authentication was not successful or was cancelled by the user. The command was NOT executed.");
			}
		}

		ctx.audit().log(d.action() == CommandDecision.Action.EXECUTE_HELD ? "COMMAND-EXECUTED-HELD" : "COMMAND-EXECUTED", command);
		ExecResult r;
		// tracked while running, so that the user can look the command up (tray icon) and cancel it if it takes long
		val control = new ExecControl();
		try (val running = runningCommands.start(ctx.name(), command, description, timeout, control::cancel)) {
			// cancel_job aborts the command the same way as the user does in the running-commands window
			Jobs.setCanceller(() -> runningCommands.cancel(running.id()));
			try {
				r = ctx.ssh().exec(command, timeout, null, control);
			} finally {
				Jobs.setCanceller(null);
			}
		}
		if (r.cancelled()) ctx.audit().log("COMMAND-CANCELLED", command);
		return deliver(ctx, "Output from: " + shorten(command), formatExec(r, timeout),
				d.action() == CommandDecision.Action.EXECUTE_HELD, command);
	}

	private boolean ensureSudoValidated(ServerContext ctx) throws Exception {
		val testRes = ctx.ssh().exec("sudo -n -v", 10);
		if (testRes.exitCode() == 0) {
			return true;
		}

		String errorMsg = null;
		for (int attempt = 0; attempt < 3; attempt++) {
			val prompt = "A sudo command is about to be executed on [" + ctx.name() + "] "
					+ ctx.config().user() + "@" + ctx.config().host()
					+ ".\nPlease enter your sudo password to unlock sudo permissions:";
			val password = review.askPassword(ctx.name(), prompt, errorMsg);
			if (password == null) {
				ctx.audit().log("SUDO-CANCELLED", ctx.config().user() + "@" + ctx.config().host());
				return false;
			}
			val authRes = ctx.ssh().exec("sudo -S -p '' -v", 15, (password + "\n").getBytes(StandardCharsets.UTF_8));
			if (authRes.exitCode() == 0) {
				ctx.audit().log("SUDO-VALIDATED", ctx.config().user() + "@" + ctx.config().host());
				return true;
			}
			errorMsg = "Authentication failed (incorrect password). Please try again.";
			ctx.audit().log("SUDO-FAILED-ATTEMPT", "Attempt " + (attempt + 1) + " failed for " + ctx.config().user() + "@" + ctx.config().host());
		}
		return false;
	}

	private static String formatExec(ExecResult r, int timeout) {
		StringBuilder sb = new StringBuilder();
		if (r.timedOut()) sb.append("[TIMEOUT after ").append(timeout).append("s - command was aborted]\n");
		if (r.cancelled()) sb.append("[CANCELLED while running (by the user or via cancel_job) - command was aborted, output may be incomplete."
				+ " Do not run it again unchanged without asking the user (unless you cancelled it yourself).]\n");
		sb.append("exit code: ").append(r.exitCode()).append('\n');
		sb.append("--- stdout ---\n").append(r.stdout());
		if (!r.stdout().endsWith("\n")) sb.append('\n');
		if (r.stdoutTruncated()) sb.append("[stdout truncated]\n");
		sb.append("--- stderr ---\n").append(r.stderr());
		if (!r.stderr().endsWith("\n")) sb.append('\n');
		if (r.stderrTruncated()) sb.append("[stderr truncated]\n");
		return sb.toString();
	}

	// ---------- Files ----------

	private ToolResult readFile(JsonNode a) throws Exception {
		ServerContext ctx;
		try {
			ctx = resolveServer(a);
		} catch (IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}

		String path = resolvePath(requireString(a, "path"));
		if (ctx.policy().isDenied(path)) {
			ctx.audit().log("READ-BLOCKED", path);
			return ToolResult.error(DENIED_MSG);
		}
		val sudo = ctx.ssh().checkAccess(path, AccessMode.READ_FILE) == Access.DENIED;
		if (sudo) {
			val refused = approveElevation(ctx, "read the file", path);
			if (refused != null) return refused;
		}
		ctx.audit().log(sudo ? "READ-SUDO" : "READ", path);
		val data = sudo
				? ctx.ssh().sudoReadFile(path, ctx.config().maxFileBytes())
				: ctx.ssh().readFile(path, ctx.config().maxFileBytes());
		String text;
		try {
			text = decodeUtf8(data);
		} catch (CharacterCodingException e) {
			return ToolResult.error("The file is not valid UTF-8 text (binary file?).");
		}
		return deliver(ctx, "Read file" + (sudo ? " (via sudo)" : "") + ": " + path, text, true, null);
	}

	/**
	 * Asks the user to approve a file operation via sudo and makes sure sudo is unlocked.
	 *
	 * @return null if approved and sudo is usable, otherwise the error result for Claude
	 */
	private ToolResult approveElevation(ServerContext ctx, String operation, String path) throws Exception {
		ctx.audit().log("SUDO-PROPOSED", operation + ": " + path);
		val d = review.approveElevation(new ElevationRequest(ctx.name(), ctx.config().user(), operation, path));
		if (!d.approved()) {
			ctx.audit().log("SUDO-REJECTED", operation + ": " + path);
			return ToolResult.error("The SSH user lacks the permission to " + operation + " '" + path + "' and the user rejected "
					+ "doing it via sudo on " + ctx.name() + "." + reasonSuffix(d.reason()));
		}
		if (!ensureSudoValidated(ctx)) {
			ctx.audit().log("SUDO-ABORTED", operation + ": " + path);
			return ToolResult.error("Sudo authentication was not successful or was cancelled by the user. Nothing was done.");
		}
		return null;
	}

	private ToolResult listDir(JsonNode a) throws Exception {
		ServerContext ctx;
		try {
			ctx = resolveServer(a);
		} catch (IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}

		val path = resolvePath(a.hasNonNull("path") ? a.get("path").asText() : ".");
		if (ctx.policy().isDenied(path)) {
			ctx.audit().log("LIST-BLOCKED", path);
			return ToolResult.error(DENIED_MSG);
		}
		val sudo = ctx.ssh().checkAccess(path, AccessMode.LIST_DIR) == Access.DENIED;
		if (sudo) {
			val refused = approveElevation(ctx, "list the directory", path);
			if (refused != null) return refused;
		}
		ctx.audit().log(sudo ? "LIST-SUDO" : "LIST", path);
		StringBuilder sb = new StringBuilder();
		val base = path.endsWith("/") ? path : path + "/";
		for (SshConnection.Entry e : sudo ? ctx.ssh().sudoList(path) : ctx.ssh().list(path)) {
			if (e.name().equals(".") || e.name().equals("..")) continue;
			if (ctx.policy().isDenied(base + e.name())) continue; // blocked entries remain invisible
			sb.append(e.directory() ? "d " : "- ")
					.append(e.name()).append(e.directory() ? "/" : "")
					.append("  ").append(e.directory() ? "" : e.size() + " B  ")
					.append(Instant.ofEpochSecond(e.mtimeEpochSeconds())).append('\n');
		}
		return deliver(ctx, "Directory" + (sudo ? " (via sudo)" : "") + ": " + path, sb.isEmpty() ? "(empty)\n" : sb.toString(), true, null);
	}

	private ToolResult editFile(JsonNode a) throws Exception {
		ServerContext ctx;
		try {
			ctx = resolveServer(a);
		} catch (IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}

		String path = resolvePath(requireString(a, "path"));
		val oldS = requireString(a, "old_string");
		val newS = requireString(a, "new_string");
		val all = a.path("replace_all").asBoolean(false);
		if (oldS.isEmpty()) return ToolResult.error("old_string must not be empty.");
		if (oldS.contains(Redactor.REPLACEMENT) || newS.contains(Redactor.REPLACEMENT))
			return ToolResult.error(PLACEHOLDER_MSG);
		if (ctx.policy().isDenied(path)) {
			ctx.audit().log("EDIT-BLOCKED", path);
			return ToolResult.error(DENIED_MSG);
		}

		val sudoRead = ctx.ssh().checkAccess(path, AccessMode.READ_FILE) == Access.DENIED;
		if (sudoRead) {
			val refused = approveElevation(ctx, "read the file (to prepare an edit)", path);
			if (refused != null) return refused;
		}
		val before = sudoRead
				? ctx.ssh().sudoReadFile(path, ctx.config().maxFileBytes())
				: ctx.ssh().readFile(path, ctx.config().maxFileBytes());
		String oldText;
		try {
			oldText = decodeUtf8(before);
		} catch (CharacterCodingException e) {
			return ToolResult.error("The file is not valid UTF-8 text (binary file?).");
		}
		val count = countOccurrences(oldText, oldS);
		if (count == 0) {
			return ToolResult.error("old_string was not found in the file. (If the content you saw was redacted by the user, "
					+ "choose a section without redacted parts.)");
		}
		if (count > 1 && !all) {
			return ToolResult.error("old_string occurs " + count + " times. Make it unique or set replace_all=true.");
		}
		String newText;
		if (all) {
			newText = oldText.replace(oldS, newS);
		} else {
			int i = oldText.indexOf(oldS);
			newText = oldText.substring(0, i) + newS + oldText.substring(i + oldS.length());
		}
		return applyChange(ctx, path, before, oldText, newText, false, sudoRead, count + " replacement(s)");
	}

	private ToolResult writeFile(JsonNode a) throws Exception {
		ServerContext ctx;
		try {
			ctx = resolveServer(a);
		} catch (IllegalArgumentException e) {
			return ToolResult.error(e.getMessage());
		}

		String path = resolvePath(requireString(a, "path"));
		val content = requireString(a, "content");
		if (content.contains(Redactor.REPLACEMENT)) return ToolResult.error(PLACEHOLDER_MSG);
		if (ctx.policy().isDenied(path)) {
			ctx.audit().log("WRITE-BLOCKED", path);
			return ToolResult.error(DENIED_MSG);
		}

		val sudoRead = ctx.ssh().checkAccess(path, AccessMode.READ_FILE) == Access.DENIED;
		if (sudoRead) {
			val refused = approveElevation(ctx, "read the existing file (to prepare overwriting it)", path);
			if (refused != null) return refused;
		}
		val before = sudoRead
				? ctx.ssh().sudoReadFileIfExists(path, ctx.config().maxFileBytes())
				: ctx.ssh().readFileIfExists(path, ctx.config().maxFileBytes());
		String oldText;
		try {
			oldText = before == null ? "" : decodeUtf8(before);
		} catch (CharacterCodingException e) {
			return ToolResult.error("The existing file is not valid UTF-8 text; refusing to overwrite it.");
		}
		return applyChange(ctx, path, before, oldText, content, before == null, sudoRead,
				before == null ? "new file" : "overwritten");
	}

	/**
	 * Permission check, diff approval, race check, local backup, write (via sudo if the SSH user lacks write permission).
	 *
	 * @param sudoRead whether the file could only be read via sudo
	 */
	private ToolResult applyChange(ServerContext ctx, String path, byte[] beforeBytes, String oldText, String newText,
								   boolean newFile, boolean sudoRead, String summary) throws Exception {
		if (oldText.equals(newText)) return ToolResult.ok("No change: the resulting content is identical.");
		val sudoWrite = ctx.ssh().checkAccess(path, AccessMode.WRITE_FILE) != Access.OK;
		ctx.audit().log(sudoWrite ? "EDIT-PROPOSED-SUDO" : "EDIT-PROPOSED", path);
		val d = review.approveEdit(new EditRequest(ctx.name(), path, oldText, newText, newFile, sudoWrite));
		if (!d.approved()) {
			ctx.audit().log("EDIT-REJECTED", path);
			return ToolResult.error("The user rejected this change on " + ctx.name() + ". The file was NOT modified." + reasonSuffix(d.reason()));
		}
		if (sudoWrite && !ensureSudoValidated(ctx)) {
			ctx.audit().log("SUDO-ABORTED", "write: " + path);
			return ToolResult.error("Sudo authentication was not successful or was cancelled by the user. The file was NOT modified.");
		}
		if (newFile) {
			if (sudoRead ? ctx.ssh().sudoExists(path) : ctx.ssh().exists(path))
				return ToolResult.error("The file appeared on the server while waiting for approval; nothing was written.");
		} else {
			val now = sudoRead
					? ctx.ssh().sudoReadFile(path, ctx.config().maxFileBytes())
					: ctx.ssh().readFile(path, ctx.config().maxFileBytes());
			if (!Arrays.equals(now, beforeBytes)) {
				return ToolResult.error("The file changed on the server while waiting for approval; nothing was written. Re-read it and try again.");
			}
			ctx.backups().save(path, beforeBytes);
		}
		val bytes = newText.getBytes(StandardCharsets.UTF_8);
		if (sudoWrite) {
			ctx.ssh().sudoWriteFile(path, bytes);
		} else {
			ctx.ssh().writeFile(path, bytes);
		}
		ctx.audit().log(sudoWrite ? "EDIT-APPLIED-SUDO" : "EDIT-APPLIED", path);
		return ToolResult.ok("File written on [" + ctx.name() + "]" + (sudoWrite ? " via sudo" : "") + ": " + path + " (" + summary + ")");
	}

	private ToolResult askUser(JsonNode a) throws Exception {
		val answer = review.askUser(requireString(a, "question"));
		return answer == null || answer.isBlank()
				? ToolResult.ok("The user did not provide an answer.")
				: ToolResult.ok(answer);
	}

	// ---------- Output review ----------

	/**
	 * Delivers output to Claude, letting the user review it first if required.
	 *
	 * @param command the command that produced the output (can be shown in the review dialog), or null
	 */
	private ToolResult deliver(ServerContext ctx, String title, String text, boolean forceReview, String command) throws InterruptedException {
		val red = ctx.redactions().apply(text);
		val warnings = new ArrayList<>(red.warnings());
		// sensitive words remaining after the saved rules were applied: let the user check the output first
		val sensitive = sensitiveWordsIn(ctx, red.text());
		if (!sensitive.isEmpty()) {
			warnings.add("The output contains possibly sensitive words: " + String.join(", ", sensitive));
		}
		boolean mustReview = forceReview || !warnings.isEmpty();
		if (!mustReview) return ToolResult.ok(red.text());
		val warning = warnings.isEmpty() ? null : String.join("\n", warnings);
		val d = review.reviewOutput(new OutputRequest(ctx.name(), title, text, red.text(), red.count(), warning, ctx.redactions(), command, ctx.sensitiveWords()));
		if (!d.send()) {
			ctx.audit().log("OUTPUT-WITHHELD", title);
			return ToolResult.error("The user withheld this output on " + ctx.name() + "." + reasonSuffix(d.reason()));
		}
		ctx.audit().log("OUTPUT-SENT", title);
		return ToolResult.ok(d.text());
	}

	/**
	 * @return the distinct sensitive words (lower case, in order of occurrence) found in the text, at most 5
	 */
	private static List<String> sensitiveWordsIn(ServerContext ctx, String text) {
		val words = new LinkedHashSet<String>();
		for (int[] m : ctx.sensitiveWords().find(text, 100)) {
			words.add(text.substring(m[0], m[1]).toLowerCase(Locale.ROOT));
			if (words.size() >= 5) break;
		}
		return List.copyOf(words);
	}

	// ---------- Helper functions ----------

	private static String resolvePath(String p) {
		if (p == null || p.isBlank()) return ".";
		return p.trim();
	}

	private static String decodeUtf8(byte[] b) throws CharacterCodingException {
		return StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(b))
				.toString();
	}

	private static int countOccurrences(String text, String sub) {
		int count = 0, idx = 0;
		while ((idx = text.indexOf(sub, idx)) != -1) {
			count++;
			idx += sub.length();
		}
		return count;
	}

	private static String reasonSuffix(String reason) {
		return (reason == null || reason.isBlank()) ? "" : " (Reason: " + reason + ")";
	}

	private static String shorten(String s) {
		String one = s.replaceAll("\\s+", " ").trim();
		return one.length() > 60 ? one.substring(0, 57) + "..." : one;
	}

	private static String requireString(JsonNode a, String field) {
		if (a == null || !a.hasNonNull(field)) throw new IllegalArgumentException("Parameter '" + field + "' is required.");
		return a.get(field).asText();
	}

	private static String optString(JsonNode a, String field) {
		return a != null && a.hasNonNull(field) ? a.get(field).asText() : null;
	}

	private record Prop(String name, String type, String description, boolean required) {
	}

	private static Prop prop(String name, String type, String description, boolean required) {
		return new Prop(name, type, description, required);
	}

	private static ObjectNode schema(Prop... props) {
		val root = JsonNodeFactory.instance.objectNode();
		root.put("type", "object");
		val properties = root.putObject("properties");
		val required = root.putArray("required");
		for (Prop p : props) {
			val n = properties.putObject(p.name());
			n.put("type", p.type());
			n.put("description", p.description());
			if (p.required()) required.add(p.name());
		}
		return root;
	}
}
