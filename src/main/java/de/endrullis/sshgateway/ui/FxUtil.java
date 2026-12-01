package de.endrullis.sshgateway.ui;

import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import lombok.val;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

final class FxUtil {
	static final String STYLESHEET = "/review.css";

	private FxUtil() {
	}

	/**
	 * Shows a window (non-blocking on the FX thread) and waits for the result in the calling thread.
	 * If the window is closed without completing the future, defaultValue applies.
	 * If the calling thread is interrupted (cancelled by Claude Code), the window is closed.
	 */
	static <T> T ask(T defaultValue, Function<CompletableFuture<T>, Stage> factory) throws InterruptedException {
		val future = new CompletableFuture<T>();
		val ref = new AtomicReference<Stage>();
		Platform.runLater(() -> {
			try {
				Stage s = factory.apply(future);
				s.setOnHidden(e -> future.complete(defaultValue));
				ref.set(s);
				s.show();
				s.toFront();
				s.requestFocus();
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});
		try {
			return future.get();
		} catch (ExecutionException e) {
			throw new IllegalStateException("UI error: " + e.getCause(), e.getCause());
		} finally {
			Platform.runLater(() -> {
				Stage s = ref.get();
				if (s != null) s.close();
			});
		}
	}

	/**
	 * Loads an FXML file located next to this class (package {@code de.endrullis.sshgateway.ui}).
	 *
	 * @param fxml       file name, e.g. "AskDialog.fxml"
	 * @param controller the controller instance to use for the {@code fx:controller} of the file,
	 *                   or null if the file declares no controller
	 * @return the root node of the loaded file
	 */
	static Parent load(String fxml, Object controller) {
		val url = FxUtil.class.getResource(fxml);
		if (url == null) throw new IllegalStateException("FXML file not found: " + fxml);
		val loader = new FXMLLoader(url);
		// use the pre-built controller (which carries the request data) instead of letting FXMLLoader instantiate one
		if (controller != null) loader.setControllerFactory(type -> controller);
		try {
			return loader.load();
		} catch (IOException e) {
			throw new UncheckedIOException("Could not load " + fxml, e);
		}
	}

	/**
	 * Creates a window for the given root; its size is taken from the root's preferred size (set in the FXML file).
	 */
	static Stage stage(String title, Parent root) {
		val stage = new Stage();
		stage.setTitle(title);
		stage.getIcons().setAll(AppIcon.fxImages());
		val scene = new Scene(root);
		scene.getStylesheets().add(stylesheet());
		stage.setScene(scene);
		stage.setAlwaysOnTop(true);
		return stage;
	}

	static String stylesheet() {
		return FxUtil.class.getResource(STYLESHEET).toExternalForm();
	}

	/**
	 * Completes the future with a value and closes the window containing the given node.
	 */
	static <T> void finish(Node source, CompletableFuture<T> future, T value) {
		future.complete(value);
		source.getScene().getWindow().hide();
	}

	/**
	 * Shows or hides a node, removing it from the layout while hidden.
	 */
	static void show(Node node, boolean visible) {
		node.setVisible(visible);
		node.setManaged(visible);
	}
}
