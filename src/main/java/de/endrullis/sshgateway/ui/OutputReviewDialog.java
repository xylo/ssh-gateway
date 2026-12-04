package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.redaction.RedactionRule;
import de.endrullis.sshgateway.redaction.RedactionStore;
import de.endrullis.sshgateway.redaction.Redactor;
import de.endrullis.sshgateway.redaction.RegexTimeoutException;
import de.endrullis.sshgateway.redaction.SensitiveWords;
import de.endrullis.sshgateway.review.ReviewService.OutputDecision;
import de.endrullis.sshgateway.review.ReviewService.OutputRequest;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import lombok.val;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.LineNumberFactory;
import org.fxmisc.richtext.model.StyleSpans;
import org.fxmisc.richtext.model.StyleSpansBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Controller for OutputReviewDialog.fxml: editor for reviewing output/file contents before passing them to Claude.
 * Replace-bar with live highlighting of all matches (optional RegEx), "Always replace" (saves the rule),
 * search bar (Ctrl+F, F3 = next) and free editing of the text.
 */
public final class OutputReviewDialog {
	private static final int MAX_MATCHES = 5000;
	private static final long REGEX_TIMEOUT_MS = 2000;
	private static final String ERROR_CLASS = "input-error";
	/** maximum share of the split pane's height the command area takes when fitted automatically */
	private static final double MAX_COMMAND_FRACTION = 0.6;
	/** safety margin added to the command's measured height, so that no scrollbar appears */
	private static final double COMMAND_AREA_EXTRA_HEIGHT = 4;
	/** height of the split pane divider (default Modena style) */
	private static final double DIVIDER_HEIGHT = 6;

	private static final byte REPLACE = 1, SEARCH = 2, CURRENT = 4, SENSITIVE = 8;

	private final OutputRequest req;
	private final RedactionStore store;
	private final SensitiveWords sensitiveWords;
	private final CompletableFuture<OutputDecision> future;
	private final PauseTransition debounce = new PauseTransition(Duration.millis(250));

	@FXML
	private Label titleLabel;
	@FXML
	private Label infoLabel;
	@FXML
	private Label sensitiveInfo;
	@FXML
	private Label warningLabel;
	@FXML
	private VirtualizedScrollPane<CodeArea> commandPane;
	@FXML
	private CodeArea commandArea;
	@FXML
	private ToggleButton showCommandButton;
	@FXML
	private SplitPane splitPane;
	@FXML
	private CodeArea area;
	@FXML
	private TextField replaceField;
	@FXML
	private CheckBox replaceRegex;
	@FXML
	private Label replaceInfo;
	@FXML
	private Tooltip replaceTooltip;
	@FXML
	private TextField searchField;
	@FXML
	private Label searchInfo;
	@FXML
	private Label status;
	@FXML
	private TextField reason;

	private List<int[]> replaceMatches = List.of();
	private List<int[]> searchMatches = List.of();
	private List<int[]> sensitiveMatches = List.of();
	private int currentSearch = -1;
	private boolean searchChanged;
	/** divider position last used for the command area, or -1 to fit it to the command's lines */
	private double commandDivider = -1;

	private OutputReviewDialog(OutputRequest req, RedactionStore store, CompletableFuture<OutputDecision> future) {
		this.req = req;
		this.store = store;
		this.sensitiveWords = req.sensitiveWords() != null ? req.sensitiveWords() : SensitiveWords.DEFAULT;
		this.future = future;
	}

	static Stage create(OutputRequest req, RedactionStore store, CompletableFuture<OutputDecision> future) {
		val controller = new OutputReviewDialog(req, store, future);
		val stage = FxUtil.stage("SSH-Gateway [" + req.server() + "] – Review Output",
				FxUtil.load("OutputReviewDialog.fxml", controller));
		controller.installShortcuts(stage);
		// the editor's viewport is laid out before it gets its final height, which may leave it scrolled down
		stage.addEventHandler(WindowEvent.WINDOW_SHOWN, e -> Platform.runLater(() -> controller.area.showParagraphAtTop(0)));
		return stage;
	}

	@FXML
	private void initialize() {
		titleLabel.setText("[" + req.server() + "] " + req.title());
		infoLabel.setText(req.autoReplacements() > 0
				? req.autoReplacements() + " replacement(s) were automatically applied by stored rules."
				: "No automatic replacements applied.");
		if (req.warning() != null) {
			warningLabel.setText("⚠ " + req.warning());
			FxUtil.show(warningLabel, true);
		}

		// original command (hidden until requested via the "Show command" button)
		if (req.command() != null) {
			commandArea.replaceText(req.command());
			ShellHighlighter.apply(commandArea, req.command(), List.of());
			// keep the command area's height when the window is resized; only the output area grows
			SplitPane.setResizableWithParent(commandPane, false);
			FxUtil.show(showCommandButton, true);
			showCommandButton.textProperty().bind(showCommandButton.selectedProperty()
					.map(selected -> selected ? "Hide command" : "Show command"));
			showCommandButton.selectedProperty().addListener((obs, was, selected) -> setCommandVisible(selected));
		}

		replaceTooltip.setText("Replaces all highlighted (yellow) parts with \"" + Redactor.REPLACEMENT + "\"");

		// editor
		area.setParagraphGraphicFactory(LineNumberFactory.get(area));
		area.replaceText(req.initialText());
		area.getUndoManager().forgetHistory();
		area.moveTo(0);

		// live update (debounced)
		debounce.setOnFinished(e -> refresh());
		area.plainTextChanges().subscribe(c -> debounce.playFromStart());
		replaceField.textProperty().addListener((o, a, b) -> debounce.playFromStart());
		replaceRegex.selectedProperty().addListener((o, a, b) -> debounce.playFromStart());
		searchField.textProperty().addListener((o, a, b) -> {
			searchChanged = true;
			debounce.playFromStart();
		});
		// initial highlighting (e.g. of sensitive words) before any edit
		refresh();
	}

	/**
	 * Ctrl+F focuses the search field, F3 / Shift+F3 jump to the next / previous match.
	 */
	private void installShortcuts(Stage stage) {
		val find = new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN);
		stage.getScene().addEventFilter(KeyEvent.KEY_PRESSED, e -> {
			if (find.match(e)) {
				searchField.requestFocus();
				searchField.selectAll();
				e.consume();
			} else if (e.getCode() == KeyCode.F3) {
				step(e.isShiftDown() ? -1 : 1);
				e.consume();
			}
		});
	}

	// ---------- Command area ----------

	/**
	 * Shows or hides the command area above the output.
	 * When shown for the first time, it is sized to fit all lines of the command;
	 * afterwards the divider position chosen by the user is kept.
	 */
	private void setCommandVisible(boolean visible) {
		val items = splitPane.getItems();
		if (visible) {
			if (!items.contains(commandPane)) items.addFirst(commandPane);
			if (commandDivider >= 0) {
				splitPane.setDividerPosition(0, commandDivider);
			} else {
				splitPane.setDividerPosition(0, fittingDividerPosition());
				// a long command may be left scrolled down by the layout pass used for measuring
				Platform.runLater(() -> commandArea.showParagraphAtTop(0));
			}
		} else if (items.contains(commandPane)) {
			commandDivider = splitPane.getDividerPositions()[0];
			items.remove(commandPane);
		}
	}

	/**
	 * Must be called right after the command area was added to the split pane.
	 *
	 * @return the divider position at which the command area shows all (wrapped) lines of the command,
	 * limited to {@link #MAX_COMMAND_FRACTION} of the available height
	 */
	private double fittingDividerPosition() {
		val splitInsets = splitPane.getInsets();
		val available = splitPane.getHeight() - splitInsets.getTop() - splitInsets.getBottom();
		if (available <= 0) return 0.3;
		// lay out the area at the maximum height, so that it knows its width (line wrapping) and renders all
		// lines that may fit; then its height estimate is exact
		splitPane.setDividerPosition(0, MAX_COMMAND_FRACTION);
		splitPane.applyCss();
		splitPane.layout();
		val contentHeight = commandArea.totalHeightEstimateProperty().getValue();
		if (contentHeight == null) return MAX_COMMAND_FRACTION;
		val insets = commandArea.getInsets();
		val needed = contentHeight + insets.getTop() + insets.getBottom() + COMMAND_AREA_EXTRA_HEIGHT + DIVIDER_HEIGHT / 2;
		return Math.min(needed / available, MAX_COMMAND_FRACTION);
	}

	// ---------- Actions (referenced from the FXML file) ----------

	@FXML
	private void onSearchNext() {
		step(1);
	}

	@FXML
	private void onSearchPrevious() {
		step(-1);
	}

	@FXML
	private void onReplace() {
		replaceAll(false);
	}

	@FXML
	private void onAlwaysReplace() {
		replaceAll(true);
	}

	@FXML
	private void onDiscard() {
		FxUtil.finish(area, future, new OutputDecision(false, null, reason.getText()));
	}

	@FXML
	private void onSend() {
		FxUtil.finish(area, future, new OutputDecision(true, area.getText(), null));
	}

	@FXML
	private void onShowRaw() {
		val root = FxUtil.load("RawOutputView.fxml", null);
		((TextArea) root.lookup("#rawText")).setText(req.rawText());
		val s = FxUtil.stage("Raw output (unchanged, view-only)", root);
		s.initOwner(area.getScene().getWindow());
		s.show();
	}

	// ---------- Calculate and highlight matches ----------

	private void refresh() {
		val text = area.getText();

		sensitiveMatches = sensitiveWords.find(text, MAX_MATCHES);
		sensitiveInfo.setText("⚠ " + countText(sensitiveMatches.size())
				+ " word(s) that often appear next to secrets (e.g. \"password\") are marked in red – please check them.");
		FxUtil.show(sensitiveInfo, !sensitiveMatches.isEmpty());

		val rq = replaceField.getText();
		List<int[]> r = findMatches(rq, replaceRegex.isSelected(), false, replaceField, replaceInfo, text);
		replaceMatches = r == null ? List.of() : r;
		if (r != null && !rq.isEmpty()) replaceInfo.setText(countText(r.size()) + " match(es)");

		val sq = searchField.getText();
		List<int[]> s = findMatches(sq, false, true, searchField, searchInfo, text);
		searchMatches = s == null ? List.of() : s;
		if (searchChanged) {
			currentSearch = searchMatches.isEmpty() ? -1 : 0;
			searchChanged = false;
			applyStyles(text.length());
			gotoCurrent();
		} else {
			if (currentSearch >= searchMatches.size()) currentSearch = searchMatches.isEmpty() ? -1 : 0;
			if (currentSearch < 0 && !searchMatches.isEmpty()) currentSearch = 0;
			applyStyles(text.length());
		}
		updateSearchInfo(s != null && !sq.isEmpty());
	}

	/**
	 * @return matches, empty list if input is empty, null on error (info label is then set)
	 */
	private List<int[]> findMatches(String q, boolean regex, boolean ignoreCase, TextField field, Label info, String text) {
		field.getStyleClass().remove(ERROR_CLASS);
		if (q.isEmpty()) {
			info.setText("");
			return List.of();
		}
		try {
			val p = ignoreCase
					? Pattern.compile(Pattern.quote(q), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
					: Redactor.compile(q, regex);
			return Redactor.findAll(p, text, MAX_MATCHES, REGEX_TIMEOUT_MS);
		} catch (PatternSyntaxException e) {
			field.getStyleClass().add(ERROR_CLASS);
			info.setText("Invalid RegEx");
			return null;
		} catch (RegexTimeoutException e) {
			field.getStyleClass().add(ERROR_CLASS);
			info.setText("RegEx too slow");
			return null;
		}
	}

	private void updateSearchInfo(boolean valid) {
		if (!valid) {
			if (searchField.getText().isEmpty()) searchInfo.setText("");
			return;
		}
		searchInfo.setText(searchMatches.isEmpty() ? "0 matches" : (currentSearch + 1) + "/" + countText(searchMatches.size()));
	}

	private static String countText(int n) {
		return n >= MAX_MATCHES ? MAX_MATCHES + "+" : String.valueOf(n);
	}

	private void applyStyles(int length) {
		if (length == 0) return;
		val flags = new byte[length];
		mark(flags, replaceMatches, REPLACE);
		mark(flags, searchMatches, SEARCH);
		mark(flags, sensitiveMatches, SENSITIVE);
		if (currentSearch >= 0 && currentSearch < searchMatches.size()) {
			mark(flags, List.of(searchMatches.get(currentSearch)), CURRENT);
		}
		StyleSpansBuilder<Collection<String>> b = new StyleSpansBuilder<>();
		int i = 0;
		while (i < length) {
			byte f = flags[i];
			int j = i + 1;
			while (j < length && flags[j] == f) j++;
			b.add(styleFor(f), j - i);
			i = j;
		}
		StyleSpans<Collection<String>> spans = b.create();
		area.setStyleSpans(0, spans);
	}

	private static void mark(byte[] flags, List<int[]> matches, byte flag) {
		for (int[] m : matches) {
			int end = Math.min(m[1], flags.length);
			for (int k = Math.max(0, m[0]); k < end; k++) flags[k] |= flag;
		}
	}

	private static Collection<String> styleFor(byte f) {
		if (f == 0) return Collections.emptyList();
		val s = new ArrayList<String>(4);
		if ((f & REPLACE) != 0) s.add("replace-match");
		if ((f & SEARCH) != 0) s.add("search-match");
		if ((f & CURRENT) != 0) s.add("search-current");
		// text color and underline only, so that it combines with the background colors above
		if ((f & SENSITIVE) != 0) s.add("sensitive-word");
		return s;
	}

	private void step(int dir) {
		if (searchMatches.isEmpty()) return;
		currentSearch = Math.floorMod(currentSearch + dir, searchMatches.size());
		applyStyles(area.getLength());
		gotoCurrent();
		updateSearchInfo(true);
	}

	private void gotoCurrent() {
		if (currentSearch < 0 || currentSearch >= searchMatches.size()) return;
		area.moveTo(searchMatches.get(currentSearch)[0]);
		area.requestFollowCaret();
	}

	// ---------- Replace ----------

	private void replaceAll(boolean remember) {
		val q = replaceField.getText();
		if (q.isEmpty()) {
			status.setText("Please enter text to replace first.");
			return;
		}
		val regex = replaceRegex.isSelected();
		Pattern p;
		try {
			p = Redactor.compile(q, regex);
		} catch (PatternSyntaxException e) {
			status.setText("Invalid RegEx – nothing changed.");
			return;
		}
		var msg = "";
		if (remember) {
			try {
				msg = store.add(new RedactionRule(q, regex))
						? "Rule saved (" + store.rules().size() + " rules total). "
						: "Rule was already saved. ";
			} catch (IOException e) {
				status.setText("Rule could not be saved: " + e.getMessage());
				return;
			}
		}
		List<int[]> matches;
		try {
			matches = Redactor.findAll(p, area.getText(), Integer.MAX_VALUE, REGEX_TIMEOUT_MS * 5);
		} catch (RegexTimeoutException e) {
			status.setText(msg + "RegEx too slow – nothing replaced in text.");
			return;
		}
		for (int i = matches.size() - 1; i >= 0; i--) {
			int[] m = matches.get(i);
			area.replaceText(m[0], m[1], Redactor.REPLACEMENT);
		}
		status.setText(msg + matches.size() + " replacement(s) made.");
		replaceField.clear();
	}
}
