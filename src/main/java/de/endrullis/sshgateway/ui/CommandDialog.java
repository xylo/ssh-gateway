package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.review.ReviewService.CommandDecision;
import de.endrullis.sshgateway.review.ReviewService.CommandDecision.Action;
import de.endrullis.sshgateway.review.ReviewService.CommandRequest;
import de.endrullis.sshgateway.security.RiskAnalyzer;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;
import javafx.stage.Stage;
import lombok.val;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.event.MouseOverTextEvent;
import org.fxmisc.richtext.model.StyleSpansBuilder;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

final class CommandDialog {
	private CommandDialog() {
	}

	static Stage create(CommandRequest req, CompletableFuture<CommandDecision> future) {
		val head = new Label("Claude wants to run a command on [" + req.server() + "]");
		head.getStyleClass().add("heading");
		val root = new VBox(10, head);
		root.setPadding(new Insets(12));

		if (req.description() != null && !req.description().isBlank()) {
			val d = new Label("Reason from Claude: " + req.description());
			d.setWrapText(true);
			root.getChildren().add(d);
		}
		if (!req.riskFlags().isEmpty()) {
			val w = new Label("⚠ Warning: " + String.join("; ", req.riskFlags()));
			w.setWrapText(true);
			w.getStyleClass().add("warning");
			root.getChildren().add(w);
		}

		val cmd = createCommandArea(req.command(), req.riskMatches());
		val cmdScroll = new VirtualizedScrollPane<>(cmd);
		VBox.setVgrow(cmdScroll, Priority.ALWAYS);

		val reason = new TextField();
		reason.setPromptText("Reason for rejection (optional – will be passed to Claude)");

		val run = new Button("Execute");
		var held = new Button("Execute with review");
		held.setTooltip(new Tooltip("Executes the command, but holds back the output until you have reviewed it."));
		val reject = new Button("Reject");

		FxUtil.finishWith(run, future, () -> new CommandDecision(Action.EXECUTE, null));
		FxUtil.finishWith(held, future, () -> new CommandDecision(Action.EXECUTE_HELD, null));
		FxUtil.finishWith(reject, future, () -> new CommandDecision(Action.REJECT, reason.getText()));

		val hint = new Label("\"Execute\" will still apply saved redaction rules to the output.");
		hint.getStyleClass().add("hint");
		val buttons = new HBox(8, reject, held, run);
		buttons.setAlignment(Pos.CENTER_RIGHT);
		root.getChildren().addAll(cmdScroll, reason, hint, buttons);

		return FxUtil.stage("SSH-Gateway [" + req.server() + "] – Approve command", root, 720, 420);
	}

	/**
	 * Creates a read-only code area showing the command, with all risky parts highlighted.
	 * Hovering over a highlighted part shows the labels of the triggering rules.
	 */
	private static CodeArea createCommandArea(String command, List<RiskAnalyzer.Match> matches) {
		val area = new CodeArea(command);
		area.setEditable(false);
		area.setWrapText(true);
		area.getStyleClass().add("mono");

		if (!command.isEmpty() && !matches.isEmpty()) {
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
			popupLabel.setStyle("-fx-background-color: #fff8e1; -fx-border-color: #b00020; -fx-padding: 4 6;"
					+ " -fx-text-fill: #b00020;");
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
				popup.show(area, p.getX(), p.getY() + 12);
			});
			area.addEventHandler(MouseOverTextEvent.MOUSE_OVER_TEXT_END, e -> popup.hide());
		}
		return area;
	}
}
