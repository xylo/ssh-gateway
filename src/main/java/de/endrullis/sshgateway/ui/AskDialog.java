package de.endrullis.sshgateway.ui;

import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.stage.Stage;

import java.util.concurrent.CompletableFuture;

/**
 * Controller for AskDialog.fxml: a free-text question from Claude to the user.
 */
public final class AskDialog {
	private final String question;
	private final CompletableFuture<String> future;

	@FXML
	private Label questionLabel;
	@FXML
	private TextArea answer;

	private AskDialog(String question, CompletableFuture<String> future) {
		this.question = question;
		this.future = future;
	}

	/**
	 * Result: answer text or null.
	 */
	static Stage create(String question, CompletableFuture<String> future) {
		return FxUtil.stage("SSH-Gateway – Question", FxUtil.load("AskDialog.fxml", new AskDialog(question, future)));
	}

	@FXML
	private void initialize() {
		questionLabel.setText(question);
	}

	@FXML
	private void onSend() {
		FxUtil.finish(answer, future, answer.getText());
	}

	@FXML
	private void onNoAnswer() {
		FxUtil.finish(answer, future, null);
	}
}
