package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.CommandDecision;
import de.endrullis.sshgateway.review.ReviewService.CommandDecision.Action;
import de.endrullis.sshgateway.review.ReviewService.CommandRequest;
import de.endrullis.sshgateway.security.RiskAnalyzer;
import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.stage.Popup;
import javafx.stage.Stage;
import lombok.val;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.event.MouseOverTextEvent;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Controller for CommandDialog.fxml: approval of a command, with shell syntax highlighting and risky parts highlighted.
 */
public final class CommandDialog {
	private final CommandRequest req;
	private final CompletableFuture<CommandDecision> future;

	@FXML
	private Label headLabel;
	@FXML
	private Label descriptionLabel;
	@FXML
	private Label warningLabel;
	@FXML
	private CodeArea commandArea;
	@FXML
	private TextField reason;

	private CommandDialog(CommandRequest req, CompletableFuture<CommandDecision> future) {
		this.req = req;
		this.future = future;
	}

	static Stage create(CommandRequest req, CompletableFuture<CommandDecision> future) {
		return FxUtil.stage("SSH-Gateway [" + req.server() + "] – Approve command",
				FxUtil.load("CommandDialog.fxml", new CommandDialog(req, future)));
	}

	@FXML
	private void initialize() {
		headLabel.setText("Claude wants to run a command on [" + req.server() + "]");
		if (req.description() != null && !req.description().isBlank()) {
			descriptionLabel.setText("Reason from Claude: " + req.description());
			FxUtil.show(descriptionLabel, true);
		}
		if (!req.riskFlags().isEmpty()) {
			warningLabel.setText("⚠ Warning: " + String.join("; ", req.riskFlags()));
			FxUtil.show(warningLabel, true);
		}
		commandArea.replaceText(req.command());
		highlight(commandArea, req.command(), req.riskMatches());
	}

	@FXML
	private void onExecute() {
		FxUtil.finish(reason, future, new CommandDecision(Action.EXECUTE, null));
	}

	@FXML
	private void onExecuteHeld() {
		FxUtil.finish(reason, future, new CommandDecision(Action.EXECUTE_HELD, null));
	}

	@FXML
	private void onReject() {
		FxUtil.finish(reason, future, new CommandDecision(Action.REJECT, reason.getText()));
	}

	/**
	 * Applies shell syntax highlighting and highlights all risky parts of the command.
	 * A risky character keeps its syntax style class and additionally gets "risk-match";
	 * the stylesheets define the risk style last, so that it takes precedence.
	 * Hovering over a risky part shows the labels of the triggering rules.
	 */
	private static void highlight(CodeArea area, String command, List<RiskAnalyzer.Match> matches) {
		ShellHighlighter.apply(area, command, matches);
		if (matches.isEmpty()) return;

		// tooltip-like popup listing the rules that apply at the hovered position
		val popupLabel = new Label();
		popupLabel.getStyleClass().add("risk-popup");
		val popup = new Popup();
		popup.getContent().add(popupLabel);
		area.setMouseOverTextDelay(Duration.ofMillis(300));
		area.addEventHandler(MouseOverTextEvent.MOUSE_OVER_TEXT_BEGIN, e -> {
			int pos = e.getCharacterIndex();
			val labels = matches.stream()
					.filter(m -> m.start() <= pos && pos < m.end())
					.map(RiskAnalyzer.Match::label)
					.distinct()
					.toList();
			if (labels.isEmpty()) return;
			popupLabel.setText("⚠ " + String.join("\n⚠ ", labels));
			val p = e.getScreenPosition();
			// applied on every show, since the theme may have changed while the popup was hidden
			Theme.apply(popup.getScene());
			popup.show(area, p.getX(), p.getY() + 12);
		});
		area.addEventHandler(MouseOverTextEvent.MOUSE_OVER_TEXT_END, e -> popup.hide());
	}
}
