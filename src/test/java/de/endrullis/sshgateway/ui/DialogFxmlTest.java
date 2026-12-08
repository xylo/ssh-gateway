package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.CommandRequest;
import de.endrullis.sshgateway.review.ReviewService.EditRequest;
import de.endrullis.sshgateway.review.ReviewService.ElevationRequest;
import de.endrullis.sshgateway.review.ReviewService.OutputRequest;
import de.endrullis.sshgateway.security.RiskAnalyzer;
import de.endrullis.sshgateway.server.RunningCommands;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.Labeled;
import javafx.scene.control.ListView;
import javafx.scene.control.SplitPane;
import javafx.scene.control.ToggleButton;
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
				val stage = factory.get();
				// creates the skins, so that lookup() also finds nodes inside skinned controls like SplitPane
				stage.getScene().getRoot().applyCss();
				result.complete(stage);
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
				new OutputRequest("srv", "Output", "raw", "initial", 0, null, null, "ls -l", null),
				null, new CompletableFuture<>()));
		assertEquals("initial", text(stage, "area"));
		val toggle = (ToggleButton) lookup(stage, "showCommandButton");
		val split = (SplitPane) lookup(stage, "splitPane");
		assertTrue(toggle.isVisible());
		// command area is only part of the split pane while shown
		assertEquals(1, split.getItems().size());

		onFx(() -> toggle.setSelected(true));
		assertEquals(2, split.getItems().size());
		assertEquals("ls -l", text(stage, "commandArea"));
		assertEquals("Hide command", toggle.getText());

		onFx(() -> toggle.setSelected(false));
		assertEquals(1, split.getItems().size());
	}

	@Test
	void runningCommandsWindow() throws Exception {
		val running = new RunningCommands();
		running.start("web", "sleep 100 # first", "Waits a while", 120, () -> {});
		running.start("db", "pg_dump big", null, 600, null);

		val stage = build(() -> RunningCommandsWindow.create(running));
		assertEquals(2, ((ListView<?>) lookup(stage, "list")).getItems().size());
		// the oldest command is selected
		assertEquals("sleep 100 # first", text(stage, "commandArea"));
		assertEquals("Waits a while", text(stage, "descriptionLabel"));
		assertTrue(text(stage, "detailsLabel").startsWith("Server: web"), text(stage, "detailsLabel"));

		// the cancel button is only enabled for cancellable commands
		val cancelButton = (javafx.scene.control.Button) lookup(stage, "cancelCommandButton");
		assertFalse(cancelButton.isDisabled());
		onFx(() -> ((ListView<?>) lookup(stage, "list")).getSelectionModel().select(1));
		assertEquals("pg_dump big", text(stage, "commandArea"));
		assertTrue(cancelButton.isDisabled());
	}

	@Test
	void formatElapsed() {
		assertEquals("0:05", RunningCommandsWindow.formatElapsed(java.time.Duration.ofSeconds(5)));
		assertEquals("12:34", RunningCommandsWindow.formatElapsed(java.time.Duration.ofSeconds(754)));
		assertEquals("2:03:04", RunningCommandsWindow.formatElapsed(java.time.Duration.ofSeconds(7384)));
	}

	/**
	 * Runs the action on the JavaFX application thread and waits until it has finished,
	 * so that subsequent assertions see its effects.
	 * Exceptions thrown by the action are rethrown (wrapped in an {@link java.util.concurrent.ExecutionException}).
	 *
	 * @param action the action to run, e.g. changing the state of a control
	 * @throws java.util.concurrent.TimeoutException if the action does not finish within 10 seconds
	 */
	private static void onFx(Runnable action) throws Exception {
		val done = new CompletableFuture<Void>();
		Platform.runLater(() -> {
			try {
				action.run();
				done.complete(null);
			} catch (Throwable t) {
				done.completeExceptionally(t);
			}
		});
		done.get(10, TimeUnit.SECONDS);
	}
}
