package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.security.RiskAnalyzer;
import lombok.val;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.StyleSpansBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight syntax highlighting for shell commands (bash/sh).
 * <p>
 * This is a heuristic tokenizer, not a full shell parser: it recognizes comments, quoted strings, variables,
 * keywords, operators, command names (the first word of each simple command) and options.
 * Unknown constructs (e.g. here-documents) simply stay unhighlighted.
 */
final class ShellHighlighter {
	static final String COMMENT = "sh-comment";
	static final String STRING = "sh-string";
	static final String VARIABLE = "sh-variable";
	static final String KEYWORD = "sh-keyword";
	static final String COMMAND = "sh-command";
	static final String OPTION = "sh-option";
	static final String OPERATOR = "sh-operator";

	private static final String VARIABLE_REGEX = "\\$(?:\\{[^}\\n]*}?|[A-Za-z_][A-Za-z0-9_]*|[0-9?#@*!$-])";

	private static final Pattern TOKEN = Pattern.compile(
			"(?<COMMENT>(?:^|(?<=[\\s;&|(]))#[^\\n]*)"
					+ "|(?<STRING>'[^']*'?|\"(?:\\\\.|[^\"\\\\])*\"?)"
					+ "|(?<VARIABLE>" + VARIABLE_REGEX + ")"
					+ "|(?<LINECONT>\\\\\\n)"
					+ "|(?<OPERATOR>&&|\\|\\||;;|[|;&]|\\d*>>?(?:&\\d*-?)?|\\d*<<?|\\$\\(|[()`])"
					+ "|(?<WORD>(?:\\\\.|[^\\s|;&<>()'\"`$\\\\])+)",
			Pattern.MULTILINE);

	private static final Pattern VARIABLE_IN_STRING = Pattern.compile(VARIABLE_REGEX);
	private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\[[^]]*])?\\+?=.*");

	private static final Pattern DURATION = Pattern.compile("\\d+(?:\\.\\d+)?[smhd]?");

	/** keywords after which a new command starts */
	private static final Set<String> COMMAND_PREFIX_KEYWORDS = Set.of(
			"if", "then", "else", "elif", "while", "until", "do", "time", "!", "{");
	private static final Set<String> KEYWORDS = Set.of(
			"if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case", "esac",
			"in", "function", "select", "time", "!", "{", "}", "[[", "]]");
	/**
	 * Commands that run their arguments as another command (e.g. in "sudo ls", "ls" is a command, too),
	 * mapped to their options that take a separate value (e.g. "sudo -u www-data ls").
	 */
	private static final Map<String, Set<String>> COMMAND_WRAPPERS = Map.ofEntries(
			Map.entry("sudo", Set.of("-u", "-g", "-h", "-p", "-C", "-D", "-r", "-t", "-T", "-U")),
			Map.entry("doas", Set.of("-u", "-C")),
			Map.entry("env", Set.of("-u", "-C", "-S")),
			Map.entry("nohup", Set.of()),
			Map.entry("nice", Set.of("-n")),
			Map.entry("ionice", Set.of("-c", "-n", "-p", "-P", "-u")),
			Map.entry("timeout", Set.of("-s", "-k")),
			Map.entry("xargs", Set.of("-a", "-d", "-E", "-I", "-L", "-n", "-P", "-s")),
			Map.entry("exec", Set.of("-a")),
			Map.entry("command", Set.of()),
			Map.entry("builtin", Set.of()),
			Map.entry("stdbuf", Set.of("-i", "-o", "-e")),
			Map.entry("watch", Set.of("-n", "-d")));

	private ShellHighlighter() {
	}

	/**
	 * @return the style class for each character of the command, or null for characters without highlighting
	 */
	static String[] highlight(String command) {
		val classes = new String[command.length()];
		val m = TOKEN.matcher(command);
		boolean commandPosition = true;
		String lastKeyword = null;
		// the wrapper command (e.g. sudo) whose arguments may contain the actual command, or null
		String wrapper = null;
		// true if the next word is the value of a wrapper option (e.g. the user in "sudo -u www-data")
		boolean skipOptionValue = false;
		boolean inBackticks = false;
		int last = 0;
		while (m.find()) {
			// an (unescaped) line break between tokens starts a new command
			if (command.substring(last, m.start()).indexOf('\n') >= 0) {
				commandPosition = true;
				lastKeyword = null;
				wrapper = null;
			}
			last = m.end();

			if (m.group("COMMENT") != null) {
				mark(classes, m, COMMENT);
			} else if (m.group("STRING") != null) {
				mark(classes, m, STRING);
				if (m.group().startsWith("\"")) markVariablesInString(classes, command, m);
				commandPosition = false;
				skipOptionValue = false;
			} else if (m.group("VARIABLE") != null) {
				mark(classes, m, VARIABLE);
				commandPosition = false;
				skipOptionValue = false;
			} else if (m.group("OPERATOR") != null) {
				mark(classes, m, OPERATOR);
				val op = m.group();
				if (op.equals("`")) inBackticks = !inBackticks;
				// a new command starts after anything but a redirection or a closing parenthesis/backtick
				val closing = op.equals(")") || (op.equals("`") && !inBackticks);
				commandPosition = !closing && !op.matches("\\d*[<>].*");
				if (commandPosition) {
					lastKeyword = null;
					wrapper = null;
				}
			} else if (m.group("WORD") != null) {
				val word = m.group();
				if ((commandPosition && KEYWORDS.contains(word)) || word.equals("]]")) {
					mark(classes, m, KEYWORD);
					lastKeyword = word;
					commandPosition = COMMAND_PREFIX_KEYWORDS.contains(word);
				} else if (!commandPosition && word.equals("in") && isListKeyword(lastKeyword)) {
					mark(classes, m, KEYWORD);
				} else if ((commandPosition || wrapper != null) && ASSIGNMENT.matcher(word).matches()) {
					// VAR=value before a command (also "env VAR=value cmd"): the command position is kept
					mark(classes, m.start(), m.start() + word.indexOf('='), VARIABLE);
				} else if (commandPosition) {
					mark(classes, m, COMMAND);
					wrapper = COMMAND_WRAPPERS.containsKey(word) ? word : null;
					commandPosition = false;
				} else if (word.startsWith("-")) {
					mark(classes, m, OPTION);
					skipOptionValue = wrapper != null && COMMAND_WRAPPERS.get(wrapper).contains(word);
				} else if (skipOptionValue) {
					skipOptionValue = false;
				} else if (wrapper != null) {
					if (wrapper.equals("timeout") && DURATION.matcher(word).matches()) continue;
					// first non-option argument of e.g. sudo is the actual command
					mark(classes, m, COMMAND);
					wrapper = COMMAND_WRAPPERS.containsKey(word) ? word : null;
				}
			}
			// LINECONT: a backslash-escaped line break continues the current command
		}
		return classes;
	}

	/**
	 * Applies shell syntax highlighting to the code area, which must contain the command.
	 * Characters covered by a risk match additionally get the style class "risk-match"
	 * (the stylesheets define it after the syntax styles, so that it takes precedence).
	 *
	 * @param riskMatches risky parts of the command, may be empty
	 */
	static void apply(CodeArea area, String command, List<RiskAnalyzer.Match> riskMatches) {
		if (command.isEmpty()) return;

		val syntax = highlight(command);
		val risky = new boolean[command.length()];
		for (val m : riskMatches) {
			for (int i = Math.max(0, m.start()); i < Math.min(m.end(), risky.length); i++) {
				risky[i] = true;
			}
		}

		// build contiguous style spans of characters with the same syntax class and risk flag
		val styleSpansBuilder = new StyleSpansBuilder<Collection<String>>();
		int i = 0;
		while (i < risky.length) {
			int j = i + 1;
			while (j < risky.length && risky[j] == risky[i] && Objects.equals(syntax[j], syntax[i])) j++;
			val styles = new ArrayList<String>(2);
			if (syntax[i] != null) styles.add(syntax[i]);
			if (risky[i]) styles.add("risk-match");
			styleSpansBuilder.add(styles, j - i);
			i = j;
		}
		area.setStyleSpans(0, styleSpansBuilder.create());
	}

	private static boolean isListKeyword(String keyword) {
		return "for".equals(keyword) || "case".equals(keyword) || "select".equals(keyword);
	}

	private static void markVariablesInString(String[] classes, String command, Matcher string) {
		val v = VARIABLE_IN_STRING.matcher(command).region(string.start(), string.end());
		while (v.find()) mark(classes, v.start(), v.end(), VARIABLE);
	}

	private static void mark(String[] classes, Matcher m, String styleClass) {
		mark(classes, m.start(), m.end(), styleClass);
	}

	private static void mark(String[] classes, int start, int end, String styleClass) {
		Arrays.fill(classes, start, end, styleClass);
	}
}
