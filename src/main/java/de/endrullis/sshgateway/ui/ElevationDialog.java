package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.ElevationDecision;
import de.endrullis.sshgateway.review.ReviewService.ElevationRequest;
import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.stage.Stage;

import java.util.concurrent.CompletableFuture;

/**
 * Controller for ElevationDialog.fxml: approval of a file operation via sudo.
 */
public final class ElevationDialog {
	private final ElevationRequest req;
	private final CompletableFuture<ElevationDecision> future;

	@FXML
	private Label headLabel;
	@FXML
	private Label pathLabel;
	@FXML
	private Label warningLabel;
	@FXML
	private TextField reason;

	private ElevationDialog(ElevationRequest req, CompletableFuture<ElevationDecision> future) {
		this.req = req;
		this.future = future;
	}

	static Stage create(ElevationRequest req, CompletableFuture<ElevationDecision> future) {
		return FxUtil.stage("SSH-Gateway [" + req.server() + "] – Approve sudo access",
				FxUtil.load("ElevationDialog.fxml", new ElevationDialog(req, future)));
	}

	@FXML
	private void initialize() {
		headLabel.setText("Claude wants to " + req.operation() + " on [" + req.server() + "] with elevated privileges");
		pathLabel.setText("[" + req.server() + "] " + req.path());
		warningLabel.setText("⚠ Warning: sudo (elevated privileges) – user '" + req.user()
				+ "' lacks the permission to " + req.operation() + ". On approval, the operation is executed via sudo.");
	}

	@FXML
	private void onReject() {
		FxUtil.finish(reason, future, new ElevationDecision(false, reason.getText()));
	}

	@FXML
	private void onApprove() {
		FxUtil.finish(reason, future, new ElevationDecision(true, null));
	}
}
