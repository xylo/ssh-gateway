package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.CommandRequest;
import de.endrullis.sshgateway.review.ReviewService.EditRequest;
import de.endrullis.sshgateway.review.ReviewService.ElevationRequest;
import de.endrullis.sshgateway.review.ReviewService.OutputRequest;
import de.endrullis.sshgateway.security.RiskAnalyzer;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.Labeled;
import javafx.scene.control.TextInputControl;
import javafx.stage.Stage;
import lombok.val;
import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Builds every dialog from its FXML file and checks that the controller filled in the request data.
 * Skipped if no JavaFX toolkit is available (e.g. on a headless machine).
 */
public class DialogFxmlTest {
	private static boolean fxAvailable;

	@BeforeAll
	static void startFx() throws InterruptedException {
		val latch = new java.util.concurrent.CountDownLatch(1);
		try {
			Platform.startup(latch::countDown);
		} catch (IllegalStateException alreadyStarted) {
			latch.countDown();
		} catch (Throwable t) {
			return;
		}
		Platform.setImplicitExit(false);
		fxAvailable = latch.await(10, TimeUnit.SECONDS);
	}

	private static Stage build(Supplier<Stage> factory) throws Exception {
		assumeTrue(fxAvailable, "JavaFX toolkit not available");
		val result = new CompletableFuture<Stage>();
		Platform.runLater(() -> {
			try {
				result.complete(factory.get());
			} catch (Throwable t) {
				result.completeExceptionally(t);
			}
		});
		return result.get(10, TimeUnit.SECONDS);
	}

	private static Node lookup(Stage stage, String id) {
		val node = stage.getScene().getRoot().lookup("#" + id);
		assertNotNull(node, "node #" + id + " not found");
		return node;
	}

	private static String text(Stage stage, String id) {
		val node = lookup(stage, id);
		if (node instanceof Labeled l) return l.getText();
		if (node instanceof TextInputControl t) return t.getText();
		if (node instanceof CodeArea c) return c.getText();
		throw new AssertionError("unsupported node type " + node.getClass());
	}

	@Test
	void askDialog() throws Exception {
		val stage = build(() -> AskDialog.create("What now?", new CompletableFuture<>()));
		assertEquals("What now?", text(stage, "questionLabel"));
	}

	@Test
	void elevationDialog() throws Exception {
		val stage = build(() -> ElevationDialog.create(
				new ElevationRequest("srv", "bob", "read the file", "/etc/x"), new CompletableFuture<>()));
		assertEquals("[srv] /etc/x", text(stage, "pathLabel"));
		assertTrue(text(stage, "warningLabel").contains("'bob'"));
	}

	@Test
	void passwordDialog() throws Exception {
		val withoutError = build(() -> PasswordDialog.create("srv", "Please enter", null, new CompletableFuture<>()));
		assertFalse(lookup(withoutError, "errorLabel").isVisible());
		val withError = build(() -> PasswordDialog.create("srv", "Please enter", "Wrong password", new CompletableFuture<>()));
		assertTrue(lookup(withError, "errorLabel").isVisible());
		assertEquals("⚠ Wrong password", text(withError, "errorLabel"));
	}

	@Test
	void editDialog() throws Exception {
		val stage = build(() -> EditDialog.create(new EditRequest("srv", "/tmp/a", "old", "new", false, true),
				"--- diff", "IntelliJ opened", () -> {
				}, new CompletableFuture<>()));
		assertEquals("--- diff", text(stage, "diffArea"));
		assertTrue(lookup(stage, "sudoWarning").isVisible());
		assertEquals("Accept and write with sudo", text(stage, "acceptButton"));
	}

	@Test
	void commandDialog() throws Exception {
		val command = "sudo ls";
		val risk = new RiskAnalyzer(List.of(), List.of());
		val stage = build(() -> CommandDialog.create(new CommandRequest("srv", command, "list files",
				risk.analyze(command), risk.findMatches(command)), new CompletableFuture<>()));
		assertEquals(command, text(stage, "commandArea"));
		assertTrue(lookup(stage, "warningLabel").isVisible());
		val area = (CodeArea) lookup(stage, "commandArea");
		assertTrue(area.getStyleAtPosition(1).contains("risk-match"));
	}

	@Test
	void outputReviewDialog() throws Exception {
		val stage = build(() -> OutputReviewDialog.create(
				new OutputRequest("srv", "Output", "raw", "initial", 0, null, null, "ls -l"),
				null, new CompletableFuture<>()));
		assertEquals("initial", text(stage, "area"));
		assertEquals("ls -l", text(stage, "commandArea"));
		assertTrue(lookup(stage, "showCommandButton").isVisible());
		assertFalse(lookup(stage, "commandArea").isVisible());
	}
}
