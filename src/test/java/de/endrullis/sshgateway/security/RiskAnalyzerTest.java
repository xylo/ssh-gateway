package de.endrullis.sshgateway.security;

import de.endrullis.sshgateway.security.RiskAnalyzer;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RiskAnalyzerTest {

	private static List<String> matchedTexts(String command, List<RiskAnalyzer.Match> matches) {
		return matches.stream().map(m -> command.substring(m.start(), m.end())).toList();
	}

	@Test
	void findsAllOccurrencesOfCriticalCommands() {
		val analyzer = new RiskAnalyzer(List.of(), List.of());
		val command = "sudo ls /root && echo hi | nc example.org 1234; sudo whoami";
		val texts = matchedTexts(command, analyzer.findMatches(command));
		assertEquals(2, texts.stream().filter("sudo"::equals).count());
		assertTrue(texts.contains("nc"));
	}

	@Test
	void doesNotMatchWordsContainingCriticalCommands() {
		val analyzer = new RiskAnalyzer(List.of(), List.of());
		assertTrue(analyzer.findMatches("echo pseudocode; ls sudoku").isEmpty());
	}

	@Test
	void findsPathHints() {
		val analyzer = new RiskAnalyzer(List.of(), List.of("/etc/shadow"));
		val command = "cat /etc/shadow";
		val matches = analyzer.findMatches(command);
		assertEquals(List.of("/etc/shadow"), matchedTexts(command, matches));
		assertEquals("May reference a denied path: /etc/shadow", matches.getFirst().label());
	}

	@Test
	void emptyCommandHasNoMatches() {
		assertTrue(new RiskAnalyzer(List.of(), List.of()).findMatches("").isEmpty());
	}
}

