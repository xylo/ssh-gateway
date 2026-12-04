package de.endrullis.sshgateway.redaction;

import lombok.val;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds words in output that often appear next to secrets (e.g. "password", "token", "geheim"),
 * so that the review dialog can draw the user's attention to them. Only a hint – nothing is replaced automatically.
 * The built-in list can be extended via {@code extraSensitiveWords} in config.json.
 */
public final class SensitiveWords {
	/**
	 * Words that are also matched as part of a longer identifier, e.g. "DB_PASSWORD" or "clientSecret".
	 */
	private static final List<String> PARTS = List.of(
			"secret", "password", "passwd", "passphrase", "passwort", "kennwort", "geheim",
			"credential", "token", "api[_-]?key", "access[_-]?key", "private[ _-]?key", "bearer",
			"schlüssel", "zugangsdaten");

	/**
	 * Short or ambiguous words that are only matched as a word of their own (not surrounded by letters),
	 * to avoid false positives like "pw" in "pwned" or "salz" in "Salzburg". "DB_PWD" still matches.
	 */
	private static final List<String> WORDS = List.of(
			"pw", "pwd", "pass", "salt", "salz", "auth", "jwt", "otp", "dsn", "pin", "cookie");

	/** Built-in words only. */
	public static final SensitiveWords DEFAULT = new SensitiveWords(List.of());

	private final Pattern pattern;

	/**
	 * @param extraWords additional words (taken literally, case-insensitive) that are matched in addition to
	 *                   the built-in ones, also as part of a longer identifier
	 */
	public SensitiveWords(List<String> extraWords) {
		val alternatives = new ArrayList<String>();
		// extra words first: at the same position the first matching alternative wins
		for (String w : extraWords) {
			if (w != null && !w.isBlank()) alternatives.add(Pattern.quote(w.strip()));
		}
		alternatives.addAll(PARTS);
		alternatives.add("(?<!\\p{L})(?:" + String.join("|", WORDS) + ")(?!\\p{L})");
		pattern = Pattern.compile(String.join("|", alternatives), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
	}

	/**
	 * @param max maximum number of matches to return
	 * @return start/end indices of all sensitive words in the text
	 */
	public List<int[]> find(String text, int max) {
		val matches = new ArrayList<int[]>();
		val m = pattern.matcher(text);
		while (matches.size() < max && m.find()) {
			matches.add(new int[]{m.start(), m.end()});
		}
		return matches;
	}
}
