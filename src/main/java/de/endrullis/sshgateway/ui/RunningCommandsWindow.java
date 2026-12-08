package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.server.RunningCommands;
import de.endrullis.sshgateway.server.RunningCommands.Running;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import lombok.val;
import org.fxmisc.richtext.CodeArea;

import java.util.List;

/**
 * Controller for RunningCommandsWindow.fxml: lists the SSH commands that are currently being executed
 * (opened via the tray icon), e.g. to check what a long-running command actually does.
 * The list and the elapsed times update automatically.
 */
public final class RunningCommandsWindow {
	/** the open window, so that the tray menu brings it to the front instead of opening a second one (FX thread only) */
	private static Stage openStage;

	private final RunningCommands running;
	private final Runnable changeListener = () -> Platform.runLater(this::reload);
	private final Timeline ticker = new Timeline(new KeyFrame(Duration.seconds(1), e -> tick()));
	/** id of the command currently shown in the details area, or -1 */
	private long shownId = -1;

	@FXML
	private Label summaryLabel;
	@FXML
	private ListView<Running> list;
	@FXML
	private Label detailsLabel;
	@FXML
	private Label descriptionLabel;
	@FXML
	private CodeArea commandArea;
	@FXML
	private Button cancelCommandButton;

	private RunningCommandsWindow(RunningCommands running) {
		this.running = running;
	}

	/**
	 * Shows the window, or brings it to the front if it is already open. May be called from any thread.
	 */
	static void show(RunningCommands running) {
		Platform.runLater(() -> {
			if (openStage == null) {
				openStage = create(running);
				openStage.addEventHandler(WindowEvent.WINDOW_HIDDEN, e -> openStage = null);
			}
			openStage.show();
			openStage.toFront();
			openStage.requestFocus();
		});
	}

	static Stage create(RunningCommands running) {
		val controller = new RunningCommandsWindow(running);
		val stage = FxUtil.stage("SSH-Gateway – Running Commands", FxUtil.load("RunningCommandsWindow.fxml", controller));
		stage.addEventHandler(WindowEvent.WINDOW_SHOWN, e -> controller.start());
		stage.addEventHandler(WindowEvent.WINDOW_HIDDEN, e -> controller.stop());
		return stage;
	}

	@FXML
	private void initialize() {
		list.setCellFactory(lv -> new ListCell<>() {
			@Override
			protected void updateItem(Running r, boolean empty) {
				super.updateItem(r, empty);
				setText(empty || r == null ? null
						: "[" + r.server() + "]  " + formatElapsed(r.elapsed()) + (r.cancelRequested() ? "  (cancelling …)" : "")
							+ "  " + firstLine(r.command()));
			}
		});
		list.getSelectionModel().selectedItemProperty().addListener((obs, old, sel) -> showDetails(sel));
		ticker.setCycleCount(Animation.INDEFINITE);
		reload();
	}

	private void start() {
		running.addListener(changeListener);
		// a command may have started or finished between initialize() and now
		reload();
		ticker.play();
	}

	private void stop() {
		running.removeListener(changeListener);
		ticker.stop();
	}

	/**
	 * Takes over the current list of running commands, keeping the selection if the command is still running.
	 */
	private void reload() {
		val selected = list.getSelectionModel().getSelectedItem();
		List<Running> items = running.list();
		list.getItems().setAll(items);
		val keep = selected == null ? null : items.stream().filter(r -> r.id() == selected.id()).findFirst().orElse(null);
		if (keep != null) {
			list.getSelectionModel().select(keep);
		} else if (!items.isEmpty()) {
			// the oldest command is the one most likely to hang
			list.getSelectionModel().selectFirst();
		}
		showDetails(list.getSelectionModel().getSelectedItem());
		summaryLabel.setText(items.isEmpty() ? "No command is currently running."
				: items.size() + " command(s) running. The list updates automatically.");
	}

	/** Updates the elapsed times once per second. */
	private void tick() {
		list.refresh();
		updateDetailsLabel(list.getSelectionModel().getSelectedItem());
	}

	private void showDetails(Running r) {
		updateDetailsLabel(r);
		cancelCommandButton.setDisable(r == null || !r.cancellable() || r.cancelRequested());
		val description = r == null ? null : r.description();
		descriptionLabel.setText(description);
		FxUtil.show(descriptionLabel, description != null && !description.isBlank());
		val id = r == null ? -1 : r.id();
		if (id != shownId) {
			// only replace the text if another command is selected, so that the user's scroll position is kept
			shownId = id;
			commandArea.replaceText(r == null ? "" : r.command());
			if (r != null) ShellHighlighter.apply(commandArea, r.command(), List.of());
			commandArea.moveTo(0);
			commandArea.showParagraphAtTop(0);
		}
	}

	private void updateDetailsLabel(Running r) {
		detailsLabel.setText(r == null ? "" : "Server: " + r.server() + "   ·   running for " + formatElapsed(r.elapsed())
				+ "   ·   timeout after " + formatElapsed(java.time.Duration.ofSeconds(r.timeoutSeconds()))
				+ (r.cancelRequested() ? "   ·   cancellation requested" : ""));
	}

	@FXML
	private void onClose() {
		list.getScene().getWindow().hide();
	}

	@FXML
	private void onCancelCommand() {
		val r = list.getSelectionModel().getSelectedItem();
		if (r == null || !r.cancellable() || r.cancelRequested()) return;
		val abort = new ButtonType("Cancel command", ButtonBar.ButtonData.OK_DONE);
		val keep = new ButtonType("Keep running", ButtonBar.ButtonData.CANCEL_CLOSE);
		val alert = new Alert(Alert.AlertType.CONFIRMATION, null, abort, keep);
		alert.initOwner(list.getScene().getWindow());
		alert.setTitle("SSH-Gateway – Cancel Command");
		alert.setHeaderText("Cancel the command on [" + r.server() + "]?");
		alert.setContentText(firstLine(r.command()) + "\n\nThe command is sent SIGTERM and its SSH channel is closed."
				+ " Aborting a command in the middle (e.g. an upgrade or a backup) may leave things half done."
				+ " Claude receives the output produced so far.");
		Theme.apply(alert.getDialogPane().getScene());
		// keep the default focus on "Keep running", so that Enter does not cancel by accident
		((Button) alert.getDialogPane().lookupButton(abort)).setDefaultButton(false);
		((Button) alert.getDialogPane().lookupButton(keep)).setDefaultButton(true);
		if (alert.showAndWait().orElse(keep) == abort) {
			// sending the signal and closing the channel are network operations: not on the FX thread
			Thread.ofVirtual().name("cancel-command").start(() -> running.cancel(r.id()));
		}
	}

	/** Formats a duration as m:ss or h:mm:ss. */
	static String formatElapsed(java.time.Duration d) {
		long s = Math.max(0, d.toSeconds());
		return s >= 3600
				? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
				: String.format("%d:%02d", s / 60, s % 60);
	}

	private static String firstLine(String command) {
		val trimmed = command.strip();
		val nl = trimmed.indexOf('\n');
		return nl < 0 ? trimmed : trimmed.substring(0, nl) + " …";
	}
}
