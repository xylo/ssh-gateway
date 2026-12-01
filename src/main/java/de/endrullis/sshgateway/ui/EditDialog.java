package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.EditDecision;
import de.endrullis.sshgateway.review.ReviewService.EditRequest;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.stage.Stage;
import lombok.val;

import java.util.concurrent.CompletableFuture;

/**
 * Controller for EditDialog.fxml: approval of a file change, showing a unified diff.
 */
public final class EditDialog {
	private final EditRequest req;
	private final String unifiedDiff;
	private final String ideaStatus;
	private final Runnable reopenIdea;
	private final CompletableFuture<EditDecision> future;

	@FXML
	private Label headLabel;
	@FXML
	private Label pathLabel;
	@FXML
	private Label sudoWarning;
	@FXML
	private Label statusLabel;
	@FXML
	private TextArea diffArea;
	@FXML
	private TextField reason;
	@FXML
	private Button acceptButton;

	private EditDialog(EditRequest req, String unifiedDiff, String ideaStatus, Runnable reopenIdea,
										 CompletableFuture<EditDecision> future) {
		this.req = req;
		this.unifiedDiff = unifiedDiff;
		this.ideaStatus = ideaStatus;
		this.reopenIdea = reopenIdea;
		this.future = future;
	}

	static Stage create(EditRequest req, String unifiedDiff, String ideaStatus, Runnable reopenIdea,
											CompletableFuture<EditDecision> future) {
		return FxUtil.stage("SSH-Gateway [" + req.server() + "] – Approve File Change",
				FxUtil.load("EditDialog.fxml", new EditDialog(req, unifiedDiff, ideaStatus, reopenIdea, future)));
	}

	@FXML
	private void initialize() {
		val actionText = req.newFile() ? "Claude wants to create a new file" : "Claude wants to change a file";
		headLabel.setText(actionText + " on [" + req.server() + "]");
		pathLabel.setText("[" + req.server() + "] " + req.path());
		statusLabel.setText(ideaStatus);
		diffArea.setText(unifiedDiff);
		if (req.sudo()) {
			FxUtil.show(sudoWarning, true);
			acceptButton.setText("Accept and write with sudo");
		}
	}

	@FXML
	private void onReopen() {
		reopenIdea.run();
	}

	@FXML
	private void onReject() {
		FxUtil.finish(reason, future, new EditDecision(false, reason.getText()));
	}

	@FXML
	private void onAccept() {
		FxUtil.finish(reason, future, new EditDecision(true, null));
	}
}
