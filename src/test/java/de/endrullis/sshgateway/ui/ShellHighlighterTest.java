package de.endrullis.sshgateway.ui;

import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static de.endrullis.sshgateway.ui.ShellHighlighter.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ShellHighlighterTest {

	/**
	 * @return the contiguous parts of the command that got the given style class
	 */
	private static List<String> tokens(String command, String styleClass) {
		val classes = ShellHighlighter.highlight(command);
		val result = new ArrayList<String>();
		int i = 0;
		while (i < classes.length) {
			if (!Objects.equals(classes[i], styleClass)) {
				i++;
				continue;
			}
			int j = i;
			while (j < classes.length && Objects.equals(classes[j], styleClass)) j++;
			result.add(command.substring(i, j));
			i = j;
		}
		return result;
	}

	@Test
	void commandsAfterOperatorsAndLineBreaks() {
		val cmd = "ls -la /tmp | grep foo && echo done\ncat file; wc -l";
		assertEquals(List.of("ls", "grep", "echo", "cat", "wc"), tokens(cmd, COMMAND));
		assertEquals(List.of("-la", "-l"), tokens(cmd, OPTION));
		assertEquals(List.of("|", "&&", ";"), tokens(cmd, OPERATOR));
	}

	@Test
	void lineContinuationDoesNotStartNewCommand() {
		assertEquals(List.of("tar"), tokens("tar -czf a.tgz \\\n  /var/log", COMMAND));
	}

	@Test
	void wrappedCommands() {
		assertEquals(List.of("sudo", "systemctl"), tokens("sudo systemctl restart nginx", COMMAND));
		assertEquals(List.of("sudo", "ls"), tokens("sudo -u www-data ls /var/www", COMMAND));
		assertEquals(List.of("timeout", "curl"), tokens("timeout 10s curl https://example.org", COMMAND));
		assertEquals(List.of("env", "printenv"), tokens("env LANG=C printenv", COMMAND));
		assertEquals(List.of("sudo", "nice", "make"), tokens("sudo nice -n 5 make", COMMAND));
	}

	@Test
	void stringsAndVariables() {
		val cmd = "echo \"home: $HOME ${USER}\" 'no $var here' $1";
		// variables inside double quotes are highlighted, the rest of the string stays a string
		assertEquals(List.of("\"home: ", " ", "\"", "'no $var here'"), tokens(cmd, STRING));
		assertEquals(List.of("$HOME", "${USER}", "$1"), tokens(cmd, VARIABLE));
	}

	@Test
	void assignmentsKeepCommandPosition() {
		val cmd = "FOO=bar BAZ=1 make all";
		assertEquals(List.of("FOO", "BAZ"), tokens(cmd, VARIABLE));
		assertEquals(List.of("make"), tokens(cmd, COMMAND));
	}

	@Test
	void keywords() {
		val cmd = "for f in *.log; do gzip \"$f\"; done; if [[ -f x ]]; then rm x; fi";
		assertEquals(List.of("for", "in", "do", "done", "if", "[[", "]]", "then", "fi"), tokens(cmd, KEYWORD));
		assertEquals(List.of("gzip", "rm"), tokens(cmd, COMMAND));
	}

	@Test
	void comments() {
		val cmd = "ls # list files\necho a#b";
		assertEquals(List.of("# list files"), tokens(cmd, COMMENT));
		assertEquals(List.of("ls", "echo"), tokens(cmd, COMMAND));
	}

	@Test
	void redirectionsAndSubstitutions() {
		val cmd = "echo $(date) `whoami` foo > out.txt 2>&1";
		assertEquals(List.of("echo", "date", "whoami"), tokens(cmd, COMMAND));
		assertEquals(List.of("$(", ")", "`", "`", ">", "2>&1"), tokens(cmd, OPERATOR));
	}

	@Test
	void emptyCommand() {
		assertEquals(0, ShellHighlighter.highlight("").length);
	}
}
