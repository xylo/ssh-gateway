package de.endrullis.sshgateway.redaction;

import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensitiveWordsTest {

	private static List<String> found(String text) {
		return found(SensitiveWords.DEFAULT, text);
	}

	private static List<String> found(SensitiveWords words, String text) {
		return words.find(text, 100).stream().map(m -> text.substring(m[0], m[1])).toList();
	}

	@Test
	void findsWordsInsideIdentifiers() {
		assertEquals(List.of("PASSWORD", "Secret", "api_key", "TOKEN"),
				found("DB_PASSWORD=x clientSecret: y api_key=z GITHUB_TOKEN"));
	}

	@Test
	void findsGermanWords() {
		assertEquals(List.of("Passwort", "geheim", "Kennwort", "Salz", "Schlüssel"),
				found("Passwort: geheim123, Kennwort, Salz, Schlüssel"));
	}

	@Test
	void shortWordsOnlyAsWordsOfTheirOwn() {
		assertEquals(List.of("pw", "PWD", "salt", "pass"), found("pw=1 DB_PWD=2 salt: 3 --pass x"));
		assertTrue(found("pwned Salzburg passage compass basalt authority").isEmpty());
	}

	@Test
	void findsPrivateKeys() {
		assertEquals(List.of("PRIVATE KEY", "PRIVATE KEY"),
				found("-----BEGIN RSA PRIVATE KEY-----\n...\n-----END RSA PRIVATE KEY-----"));
	}

	@Test
	void respectsMaximum() {
		assertEquals(2, SensitiveWords.DEFAULT.find("token token token", 2).size());
	}

	@Test
	void extraWordsAreMatchedLiterallyAndCaseInsensitive() {
		val words = new SensitiveWords(List.of("Tresor", "a.b", " "));
		assertEquals(List.of("TRESOR", "tresor", "Tresor", "a.b", "password"), found(words, "MY_TRESOR=1 tresorTresor? a.b axb password"));
	}
}
