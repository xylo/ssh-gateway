package de.endrullis.sshgateway.ui;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.stage.Stage;

import java.util.concurrent.CompletableFuture;

/**
 * Controller for PasswordDialog.fxml: asks for the sudo password of a server.
 */
public final class PasswordDialog {
	private final String server;
	private final String prompt;
	private final String errorMessage;
	private final CompletableFuture<String> future;

	@FXML
	private Label headLabel;
	@FXML
	private Label promptLabel;
	@FXML
	private Label errorLabel;
	@FXML
	private PasswordField passwordField;

	private PasswordDialog(String server, String prompt, String errorMessage, CompletableFuture<String> future) {
		this.server = server;
		this.prompt = prompt;
		this.errorMessage = errorMessage;
		this.future = future;
	}

	/**
	 * Result: entered password or null if cancelled.
	 */
	static Stage create(String server, String prompt, String errorMessage, CompletableFuture<String> future) {
		return FxUtil.stage("SSH-Gateway [" + server + "] – Sudo Password",
				FxUtil.load("PasswordDialog.fxml", new PasswordDialog(server, prompt, errorMessage, future)));
	}

	@FXML
	private void initialize() {
		headLabel.setText("Sudo Authentication Required [" + server + "]");
		promptLabel.setText(prompt);
		if (errorMessage != null && !errorMessage.isBlank()) {
			errorLabel.setText("⚠ " + errorMessage);
			FxUtil.show(errorLabel, true);
		}
		Platform.runLater(passwordField::requestFocus);
	}

	@FXML
	private void onAuthenticate() {
		FxUtil.finish(passwordField, future, passwordField.getText());
	}

	@FXML
	private void onCancel() {
		FxUtil.finish(passwordField, future, null);
	}
}
