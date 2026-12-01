package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.ElevationDecision;
import de.endrullis.sshgateway.review.ReviewService.ElevationRequest;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import lombok.val;

import java.util.concurrent.CompletableFuture;

final class ElevationDialog {
	private ElevationDialog() {
	}

	static Stage create(ElevationRequest req, CompletableFuture<ElevationDecision> future) {
		val head = new Label("Claude wants to " + req.operation() + " on [" + req.server() + "] with elevated privileges");
		head.setWrapText(true);
		head.getStyleClass().add("heading");
		val path = new Label("[" + req.server() + "] " + req.path());
		path.getStyleClass().add("mono");

		val w = new Label("⚠ Warning: sudo (elevated privileges) – user '" + req.user()
				+ "' lacks the permission to " + req.operation() + ". On approval, the operation is executed via sudo.");
		w.setWrapText(true);
		w.getStyleClass().add("warning");

		val reason = new TextField();
		reason.setPromptText("Reason for rejection (optional – will be passed to Claude)");

		val reject = new Button("Reject");
		val approve = new Button("Execute with sudo");
		FxUtil.finishWith(reject, future, () -> new ElevationDecision(false, reason.getText()));
		FxUtil.finishWith(approve, future, () -> new ElevationDecision(true, null));

		val buttons = new HBox(8, reject, approve);
		buttons.setAlignment(Pos.CENTER_RIGHT);

		val root = new VBox(10, head, path, w, reason, buttons);
		root.setPadding(new Insets(12));
		return FxUtil.stage("SSH-Gateway [" + req.server() + "] – Approve sudo access", root, 640, 260);
	}
}
