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
import org.fxmisc.richtext.model.StyleSpansBuilder;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Controller for CommandDialog.fxml: approval of a command, with risky parts highlighted.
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
		highlightRisks(commandArea, req.command(), req.riskMatches());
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
	 * Highlights all risky parts of the command.
	 * Hovering over a highlighted part shows the labels of the triggering rules.
	 */
	private static void highlightRisks(CodeArea area, String command, List<RiskAnalyzer.Match> matches) {
		if (command.isEmpty() || matches.isEmpty()) return;

		// mark every character covered by at least one match, then build contiguous style spans
		val risky = new boolean[command.length()];
		for (val m : matches) {
			for (int i = Math.max(0, m.start()); i < Math.min(m.end(), risky.length); i++) {
				risky[i] = true;
			}
		}
		val styleSpansBuilder = new StyleSpansBuilder<Collection<String>>();
		int i = 0;
		while (i < risky.length) {
			boolean r = risky[i];
			int j = i + 1;
			while (j < risky.length && risky[j] == r) j++;
			styleSpansBuilder.add(r ? List.of("risk-match") : List.of(), j - i);
			i = j;
		}
		area.setStyleSpans(0, styleSpansBuilder.create());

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
