package de.endrullis.sshgateway.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.endrullis.sshgateway.config.GatewayConfig;
import de.endrullis.sshgateway.config.ServerConfig;
import de.endrullis.sshgateway.mcp.GatewayTools;
import de.endrullis.sshgateway.mcp.ToolResult;
import de.endrullis.sshgateway.redaction.RedactionStore;
import de.endrullis.sshgateway.review.ReviewService;
import de.endrullis.sshgateway.security.AuditLog;
import de.endrullis.sshgateway.security.Backups;
import de.endrullis.sshgateway.security.PathPolicy;
import de.endrullis.sshgateway.security.RiskAnalyzer;
import de.endrullis.sshgateway.server.RunningCommands;
import de.endrullis.sshgateway.server.ServerContext;
import de.endrullis.sshgateway.ssh.ExecControl;
import de.endrullis.sshgateway.ssh.ExecResult;
import de.endrullis.sshgateway.ssh.SshConnection;
import de.endrullis.sshgateway.ssh.SshConnection.Access;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GatewayToolsSudoTest {
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private ServerConfig serverCfg;
	private GatewayConfig cfg;
	private TestSshConnection ssh;
	private TestReviewService review;
	private GatewayTools tools;
	private RunningCommands runningCommands;
	private ServerContext ctx;

	static class TestSshConnection extends SshConnection {
		record ExecCall(String command, int timeout, byte[] stdin) {}
		final List<ExecCall> calls = new ArrayList<>();
		int sudoValidateExitCode = 1; // Default: sudo -n -v fails (not unlocked)
		int sudoAuthExitCode = 0;     // Default: sudo -S -p '' -v succeeds
		Runnable onExec; // called during every exec, e.g. to inspect the running commands

		Access readAccess = Access.OK;
		Access listAccess = Access.OK;
		Access writeAccess = Access.OK;
		final List<String> fileOps = new ArrayList<>();
		final byte[] fileContent = "line one\nline two\n".getBytes(StandardCharsets.UTF_8);

		TestSshConnection(ServerConfig cfg) {
			super(cfg);
		}

		@Override
		public Access checkAccess(String path, AccessMode mode) {
			return switch (mode) {
				case READ_FILE -> readAccess;
				case LIST_DIR -> listAccess;
				case WRITE_FILE -> writeAccess;
			};
		}

		@Override
		public byte[] readFileIfExists(String path, long maxBytes) {
			fileOps.add("read " + path);
			return fileContent;
		}

		@Override
		public byte[] sudoReadFileIfExists(String path, long maxBytes) {
			fileOps.add("sudo-read " + path);
			return fileContent;
		}

		@Override
		public void writeFile(String path, byte[] content) {
			fileOps.add("write " + path);
		}

		@Override
		public void sudoWriteFile(String path, byte[] content) {
			fileOps.add("sudo-write " + path);
		}

		@Override
		public List<Entry> list(String path) {
			fileOps.add("list " + path);
			return List.of(new Entry("a.txt", false, 3, 0));
		}

		@Override
		public List<Entry> sudoList(String path) {
			fileOps.add("sudo-list " + path);
			return List.of(new Entry("secret-dir", true, 0, 0));
		}

		@Override
		public ExecResult exec(String command, int timeoutSeconds, byte[] stdin, ExecControl control) {
			calls.add(new ExecCall(command, timeoutSeconds, stdin));
			if (onExec != null) onExec.run();
			if (control != null && control.isCancelled()) {
				return new ExecResult(-1, "partial output", "", false, false, false, true);
			}
			if ("sudo -n -v".equals(command)) {
				return new ExecResult(sudoValidateExitCode, "", sudoValidateExitCode == 0 ? "" : "sudo: a password is required", false, false, false);
			}
			if ("sudo -S -p '' -v".equals(command)) {
				return new ExecResult(sudoAuthExitCode, "", sudoAuthExitCode == 0 ? "" : "sudo: 1 incorrect password attempt", false, false, false);
			}
			return new ExecResult(0, "success output for: " + command, "", false, false, false);
		}
	}

	static class TestReviewService implements ReviewService {
		CommandDecision commandDecision = new CommandDecision(CommandDecision.Action.EXECUTE, null);
		final List<String> passwordPrompts = new ArrayList<>();
		final List<String> passwordErrors = new ArrayList<>();
		String nextPassword = "secret-password";
		final AtomicInteger askPasswordCalls = new AtomicInteger();
		final List<EditRequest> editRequests = new ArrayList<>();
		final List<ElevationRequest> elevationRequests = new ArrayList<>();
		final List<OutputRequest> outputRequests = new ArrayList<>();
		ElevationDecision elevationDecision = new ElevationDecision(true, null);

		@Override
		public CommandDecision approveCommand(CommandRequest request) {
			return commandDecision;
		}

		@Override
		public OutputDecision reviewOutput(OutputRequest request) {
			outputRequests.add(request);
			return new OutputDecision(true, request.initialText(), null);
		}

		@Override
		public EditDecision approveEdit(EditRequest request) {
			editRequests.add(request);
			return new EditDecision(true, null);
		}

		@Override
		public ElevationDecision approveElevation(ElevationRequest request) {
			elevationRequests.add(request);
			return elevationDecision;
		}

		@Override
		public String askUser(String question) {
			return "user answer";
		}

		@Override
		public String askPassword(String server, String prompt, String errorMessage) {
			askPasswordCalls.incrementAndGet();
			passwordPrompts.add(prompt);
			passwordErrors.add(errorMessage);
			return nextPassword;
		}
	}

	@BeforeEach
	void setUp() throws IOException {
		File tempDir = Files.createTempDirectory("sshgw-test").toFile();
		tempDir.deleteOnExit();
		File auditFile = new File(tempDir, "audit.log");
		File redactionFile = new File(tempDir, "redactions.json");
		File backupsDir = new File(tempDir, "backups");

		serverCfg = new ServerConfig(
				"testserver", "test.example.com", 22, "testuser", null, null,
				List.of(), List.of(), List.of(), List.of(),
				30, 100_000, 100_000
		);

		cfg = new GatewayConfig(
				Map.of("testserver", serverCfg), "testserver", "idea",
				30, 100_000, 100_000, 51823,
				List.of(), List.of(), List.of(), List.of(), null, null
		);

		ssh = new TestSshConnection(serverCfg);
		review = new TestReviewService();
		AuditLog audit = new AuditLog(auditFile.toPath());
		RedactionStore store = new RedactionStore(redactionFile.toPath());
		PathPolicy policy = new PathPolicy(serverCfg.denyPaths());
		RiskAnalyzer risk = new RiskAnalyzer(serverCfg.extraRiskPatterns(), policy.literalHints());
		Backups backups = new Backups(backupsDir.toPath());

		ctx = new ServerContext("testserver", serverCfg, ssh, store, policy, risk, backups, audit, List.of());
		runningCommands = new RunningCommands();
		tools = new GatewayTools(Map.of("testserver", ctx), "testserver", review, runningCommands);
	}

	private ToolResult callRunCommand(GatewayTools gTools, String command) throws Exception {
		ObjectNode args = MAPPER.createObjectNode();
		args.put("command", command);
		return gTools.definitions().stream()
				.filter(t -> t.name().equals("run_command"))
				.findFirst()
				.orElseThrow()
				.handler()
				.call(args);
	}

	private static ToolResult callTool(GatewayTools gTools, String name, ObjectNode args) throws Exception {
		return gTools.definitions().stream()
				.filter(t -> t.name().equals(name))
				.findFirst()
				.orElseThrow()
				.handler()
				.call(args);
	}

	@Test
	void testCheckJobToolOnlyExistsWhenJobsAreEnabled() {
		assertTrue(tools.definitions().stream().noneMatch(t -> t.name().equals("check_job")));
		var withJobs = new GatewayTools(Map.of("testserver", ctx), "testserver", review, runningCommands, Duration.ofSeconds(90));
		assertTrue(withJobs.definitions().stream().anyMatch(t -> t.name().equals("check_job")));
	}

	@Test
	void testSlowApprovalIsAnsweredWithJobIdAndResultIsFetchedViaCheckJob() throws Exception {
		var approve = new CountDownLatch(1);
		var slowReview = new TestReviewService() {
			@Override
			public CommandDecision approveCommand(CommandRequest request) {
				try {
					approve.await();
				} catch (InterruptedException e) {
					throw new IllegalStateException(e);
				}
				return commandDecision;
			}
		};
		var jobTools = new GatewayTools(Map.of("testserver", ctx), "testserver", slowReview, runningCommands, Duration.ofMillis(200));

		ToolResult early = callRunCommand(jobTools, "uptime");
		assertFalse(early.isError());
		assertTrue(early.text().contains("awaiting_user"), early.text());
		assertTrue(early.text().contains("run_command on testserver: uptime"), early.text());
		assertTrue(ssh.calls.isEmpty(), "the command must not run before it is approved");
		String jobId = JobsTest.jobId(early);

		ObjectNode checkArgs = MAPPER.createObjectNode();
		checkArgs.put("job_id", jobId);
		ToolResult pending = callTool(jobTools, "check_job", checkArgs);
		assertTrue(pending.text().contains("has not finished yet"), pending.text());

		approve.countDown();
		ToolResult result = callTool(jobTools, "check_job", checkArgs);
		assertFalse(result.isError(), result.text());
		assertTrue(result.text().contains("success output for: uptime"), result.text());
		assertTrue(callTool(jobTools, "check_job", checkArgs).isError(), "a result is returned only once");
	}

	@Test
	void testRunningCommandCanBeCancelledViaCancelJob() throws Exception {
		// the command "runs" until it is cancelled
		ssh.onExec = () -> {
			for (int i = 0; i < 1000 && !runningCommands.list().getFirst().cancelRequested(); i++) {
				try {
					Thread.sleep(10);
				} catch (InterruptedException e) {
					throw new IllegalStateException(e);
				}
			}
		};
		var jobTools = new GatewayTools(Map.of("testserver", ctx), "testserver", review, runningCommands, Duration.ofMillis(200));

		ToolResult early = callRunCommand(jobTools, "sleep 100");
		assertTrue(early.text().contains("running"), early.text());
		ObjectNode args = MAPPER.createObjectNode();
		args.put("job_id", JobsTest.jobId(early));
		ToolResult res = callTool(jobTools, "cancel_job", args);
		assertFalse(res.isError(), res.text());
		assertTrue(res.text().startsWith("Cancellation requested."), res.text());
		assertTrue(res.text().contains("[CANCELLED while running"), res.text());
		assertTrue(res.text().contains("partial output"), res.text());
		assertTrue(runningCommands.list().isEmpty());
	}

	@Test
	void testCommandIsTrackedWhileRunning() throws Exception {
		List<List<RunningCommands.Running>> seen = new ArrayList<>();
		ssh.onExec = () -> seen.add(runningCommands.list());

		ToolResult res = callRunCommand(tools, "sleep 100");
		assertFalse(res.isError());
		assertEquals(1, seen.size());
		assertEquals(1, seen.getFirst().size());
		assertEquals("testserver", seen.getFirst().getFirst().server());
		assertEquals("sleep 100", seen.getFirst().getFirst().command());
		// removed again after the command has finished
		assertTrue(runningCommands.list().isEmpty());
	}

	@Test
	void testCommandCanBeCancelledWhileRunning() throws Exception {
		ssh.onExec = () -> assertTrue(runningCommands.cancel(runningCommands.list().getFirst().id()));

		ToolResult res = callRunCommand(tools, "sleep 100");
		assertFalse(res.isError());
		assertTrue(res.text().contains("[CANCELLED while running"), res.text());
		assertTrue(res.text().contains("partial output"), res.text());
		assertTrue(runningCommands.list().isEmpty());
	}

	@Test
	void testOutputWithoutSensitiveWordsIsSentWithoutReview() throws Exception {
		ToolResult res = callRunCommand(tools, "echo hello");
		assertFalse(res.isError());
		assertTrue(review.outputRequests.isEmpty());
	}

	@Test
	void testOutputWithSensitiveWordsOpensReview() throws Exception {
		// the mock output repeats the command, so it contains "Password" and "token"
		ToolResult res = callRunCommand(tools, "echo Password token password");
		assertFalse(res.isError());
		assertEquals(1, review.outputRequests.size());
		String warning = review.outputRequests.getFirst().warning();
		assertNotNull(warning);
		assertTrue(warning.contains("possibly sensitive words: password, token"), warning);
	}

	@Test
	void testNonSudoCommandDoesNotCheckSudo() throws Exception {
		ToolResult res = callRunCommand(tools, "ls -la /var/log");
		assertFalse(res.isError());
		assertEquals(1, ssh.calls.size());
		assertEquals("ls -la /var/log", ssh.calls.getFirst().command());
		assertEquals(0, review.askPasswordCalls.get());
	}

	@Test
	void testSudoCommandAlreadyUnlocked() throws Exception {
		ssh.sudoValidateExitCode = 0; // Already unlocked

		ToolResult res = callRunCommand(tools, "sudo systemctl status nginx");
		assertFalse(res.isError());
		assertEquals(2, ssh.calls.size());
		assertEquals("sudo -n -v", ssh.calls.get(0).command());
		assertEquals("sudo systemctl status nginx", ssh.calls.get(1).command());
		assertEquals(0, review.askPasswordCalls.get());
	}

	@Test
	void testSudoCommandNeedsPasswordAndSucceeds() throws Exception {
		ssh.sudoValidateExitCode = 1; // Needs password
		ssh.sudoAuthExitCode = 0;     // Auth succeeds
		review.nextPassword = "correct-password";

		ToolResult res = callRunCommand(tools, "sudo apt update");
		assertFalse(res.isError());
		assertEquals(3, ssh.calls.size());
		assertEquals("sudo -n -v", ssh.calls.get(0).command());
		assertEquals("sudo -S -p '' -v", ssh.calls.get(1).command());
		assertArrayEquals("correct-password\n".getBytes(StandardCharsets.UTF_8), ssh.calls.get(1).stdin());
		assertEquals("sudo apt update", ssh.calls.get(2).command());
		assertEquals(1, review.askPasswordCalls.get());
		assertNull(review.passwordErrors.getFirst());
	}

	@Test
	void testSudoCommandRetryAfterWrongPassword() throws Exception {
		ssh.sudoValidateExitCode = 1;
		review.askPasswordCalls.set(0);

		// First password attempt fails, second succeeds
		TestSshConnection retrySsh = new TestSshConnection(serverCfg) {
			int authCount = 0;
			@Override
			public ExecResult exec(String command, int timeoutSeconds, byte[] stdin, ExecControl control) {
				calls.add(new ExecCall(command, timeoutSeconds, stdin));
				if ("sudo -n -v".equals(command)) {
					return new ExecResult(1, "", "password required", false, false, false);
				}
				if ("sudo -S -p '' -v".equals(command)) {
					authCount++;
					int exit = (authCount == 1) ? 1 : 0;
					return new ExecResult(exit, "", exit == 0 ? "" : "incorrect password", false, false, false);
				}
				return new ExecResult(0, "success", "", false, false, false);
			}
		};

		File tempDir = Files.createTempDirectory("sshgw-test2").toFile();
		tempDir.deleteOnExit();
		AuditLog audit = new AuditLog(new File(tempDir, "audit.log").toPath());
		RedactionStore store = new RedactionStore(new File(tempDir, "redactions.json").toPath());
		PathPolicy policy = new PathPolicy(serverCfg.denyPaths());
		RiskAnalyzer risk = new RiskAnalyzer(serverCfg.extraRiskPatterns(), policy.literalHints());
		Backups backups = new Backups(new File(tempDir, "backups").toPath());
		ServerContext retryCtx = new ServerContext("testserver", serverCfg, retrySsh, store, policy, risk, backups, audit, List.of());
		GatewayTools toolsWithRetry = new GatewayTools(Map.of("testserver", retryCtx), "testserver", review);

		ToolResult res = callRunCommand(toolsWithRetry, "sudo reboot");

		assertFalse(res.isError());
		assertEquals(2, review.askPasswordCalls.get());
		assertNull(review.passwordErrors.get(0));
		assertNotNull(review.passwordErrors.get(1));
		assertTrue(review.passwordErrors.get(1).contains("Authentication failed"));
	}

	@Test
	void testSudoCommandCancelledByUser() throws Exception {
		ssh.sudoValidateExitCode = 1;
		review.nextPassword = null; // User clicked Cancel

		ToolResult res = callRunCommand(tools, "sudo rm -rf /tmp/test");
		assertTrue(res.isError());
		assertTrue(res.text().contains("cancelled"));
		assertEquals(1, ssh.calls.size());
		assertEquals("sudo -n -v", ssh.calls.getFirst().command());
		assertEquals(1, review.askPasswordCalls.get());
	}

	@Test
	void testSudoCommandRejectedInApprovalDialog() throws Exception {
		review.commandDecision = new ReviewService.CommandDecision(ReviewService.CommandDecision.Action.REJECT, "Not allowed by policy");

		ToolResult res = callRunCommand(tools, "sudo touch /root/test");
		assertTrue(res.isError());
		assertTrue(res.text().contains("rejected"));
		assertEquals(0, ssh.calls.size());
		assertEquals(0, review.askPasswordCalls.get());
	}

	// ---------- File tools with elevated privileges ----------

	private ToolResult callTool(String name, ObjectNode args) throws Exception {
		return tools.definitions().stream()
				.filter(t -> t.name().equals(name))
				.findFirst()
				.orElseThrow()
				.handler()
				.call(args);
	}

	@Test
	void testReadFileWithOwnPermissionsDoesNotUseSudo() throws Exception {
		ToolResult res = callTool("read_file", MAPPER.createObjectNode().put("path", "/etc/hosts"));
		assertFalse(res.isError());
		assertEquals(List.of("read /etc/hosts"), ssh.fileOps);
		assertTrue(review.elevationRequests.isEmpty());
		assertTrue(ssh.calls.isEmpty());
	}

	@Test
	void testReadFileDeniedUsesSudoAfterApproval() throws Exception {
		ssh.readAccess = Access.DENIED;
		ssh.sudoValidateExitCode = 0;

		ToolResult res = callTool("read_file", MAPPER.createObjectNode().put("path", "/etc/protected.conf"));
		assertFalse(res.isError());
		assertEquals(1, review.elevationRequests.size());
		assertEquals("/etc/protected.conf", review.elevationRequests.getFirst().path());
		assertEquals("testuser", review.elevationRequests.getFirst().user());
		assertEquals("sudo -n -v", ssh.calls.getFirst().command());
		assertEquals(List.of("sudo-read /etc/protected.conf"), ssh.fileOps);
		assertTrue(review.outputRequests.getFirst().title().contains("via sudo"));
		assertNull(review.outputRequests.getFirst().command(), "file reads have no originating command");
	}

	@Test
	void testReadFileDeniedAndElevationRejected() throws Exception {
		ssh.readAccess = Access.DENIED;
		review.elevationDecision = new ReviewService.ElevationDecision(false, "not needed");

		ToolResult res = callTool("read_file", MAPPER.createObjectNode().put("path", "/etc/protected.conf"));
		assertTrue(res.isError());
		assertTrue(res.text().contains("rejected"));
		assertTrue(res.text().contains("not needed"));
		assertTrue(ssh.fileOps.isEmpty());
		assertTrue(ssh.calls.isEmpty());
		assertEquals(0, review.askPasswordCalls.get());
	}

	@Test
	void testReadFileDeniedAndSudoPasswordCancelled() throws Exception {
		ssh.readAccess = Access.DENIED;
		review.nextPassword = null;

		ToolResult res = callTool("read_file", MAPPER.createObjectNode().put("path", "/etc/protected.conf"));
		assertTrue(res.isError());
		assertTrue(res.text().contains("cancelled"));
		assertTrue(ssh.fileOps.isEmpty());
	}

	@Test
	void testListDirDeniedUsesSudo() throws Exception {
		ssh.listAccess = Access.DENIED;
		ssh.sudoValidateExitCode = 0;

		ToolResult res = callTool("list_dir", MAPPER.createObjectNode().put("path", "/root"));
		assertFalse(res.isError());
		assertEquals(1, review.elevationRequests.size());
		assertEquals(List.of("sudo-list /root"), ssh.fileOps);
		assertTrue(res.text().contains("secret-dir/"));
	}

	@Test
	void testEditFileNotWritableIsWrittenViaSudo() throws Exception {
		ssh.writeAccess = Access.DENIED;
		ssh.sudoValidateExitCode = 0;

		ObjectNode args = MAPPER.createObjectNode()
				.put("path", "/etc/app.conf").put("old_string", "line two").put("new_string", "line 2");
		ToolResult res = callTool("edit_file", args);
		assertFalse(res.isError(), res.text());
		// readable as user -> no separate elevation dialog, the diff dialog shows the sudo warning
		assertTrue(review.elevationRequests.isEmpty());
		assertTrue(review.editRequests.getFirst().sudo());
		assertEquals(List.of("read /etc/app.conf", "read /etc/app.conf", "sudo-write /etc/app.conf"), ssh.fileOps);
		assertTrue(res.text().contains("via sudo"));
	}

	@Test
	void testEditFileWritableDoesNotUseSudo() throws Exception {
		ObjectNode args = MAPPER.createObjectNode()
				.put("path", "app.conf").put("old_string", "line two").put("new_string", "line 2");
		ToolResult res = callTool("edit_file", args);
		assertFalse(res.isError(), res.text());
		assertFalse(review.editRequests.getFirst().sudo());
		assertEquals(List.of("read app.conf", "read app.conf", "write app.conf"), ssh.fileOps);
		assertTrue(ssh.calls.isEmpty());
	}

	@Test
	void testWriteFileUnreadableAndUnwritableUsesSudoForBoth() throws Exception {
		ssh.readAccess = Access.DENIED;
		ssh.writeAccess = Access.DENIED;
		ssh.sudoValidateExitCode = 0;

		ObjectNode args = MAPPER.createObjectNode().put("path", "/etc/secret.conf").put("content", "new content\n");
		ToolResult res = callTool("write_file", args);
		assertFalse(res.isError(), res.text());
		assertEquals(1, review.elevationRequests.size());
		assertTrue(review.editRequests.getFirst().sudo());
		assertEquals(List.of("sudo-read /etc/secret.conf", "sudo-read /etc/secret.conf", "sudo-write /etc/secret.conf"), ssh.fileOps);
	}
}
