package de.endrullis.sshgateway.review;

import de.endrullis.sshgateway.redaction.RedactionStore;
import de.endrullis.sshgateway.redaction.SensitiveWords;
import de.endrullis.sshgateway.security.RiskAnalyzer;

import java.util.List;

/**
 * Interface for user decisions. The implementation (JavaFX) is interchangeable –
 * later, for example, with an IntelliJ plugin. All methods block until the user has made a decision.
 */
public interface ReviewService {

	/**
	 * @param riskFlags   labels of all risk rules triggered by the command
	 * @param riskMatches text ranges in the command that triggered a risk rule (for highlighting)
	 */
	record CommandRequest(String server, String command, String description, List<String> riskFlags,
						  List<RiskAnalyzer.Match> riskMatches) {
	}

	record CommandDecision(Action action, String reason) {
		public enum Action {EXECUTE, EXECUTE_HELD, REJECT}
	}

	/**
	 * @param server           the target server name
	 * @param rawText          unmodified output
	 * @param initialText      output after automatic replacements (initial editor content)
	 * @param autoReplacements number of automatic replacements made
	 * @param warning          note (e.g., rule could not be applied) or null
	 * @param store            the server's redaction store for saving "Always replace" rules
	 * @param command          the command that produced the output, or null if it does not stem from a command
	 * @param sensitiveWords   words to highlight in the output, or null for the built-in ones
	 */
	record OutputRequest(String server, String title, String rawText, String initialText, int autoReplacements, String warning,
						 RedactionStore store, String command, SensitiveWords sensitiveWords) {
	}

	record OutputDecision(boolean send, String text, String reason) {
	}

	/**
	 * @param sudo true if the SSH user lacks write permission and the file will be written via sudo
	 */
	record EditRequest(String server, String path, String oldText, String newText, boolean newFile, boolean sudo) {
	}

	record EditDecision(boolean approved, String reason) {
	}

	/**
	 * A file operation that the SSH user cannot perform with its own permissions.
	 *
	 * @param user      the SSH user lacking the permission
	 * @param operation human-readable description, e.g. "read the file"
	 */
	record ElevationRequest(String server, String user, String operation, String path) {
	}

	record ElevationDecision(boolean approved, String reason) {
	}

	CommandDecision approveCommand(CommandRequest request) throws InterruptedException;

	OutputDecision reviewOutput(OutputRequest request) throws InterruptedException;

	EditDecision approveEdit(EditRequest request) throws InterruptedException;

	/**
	 * Asks whether a file operation may be executed via sudo because the SSH user lacks the permission.
	 */
	ElevationDecision approveElevation(ElevationRequest request) throws InterruptedException;

	/**
	 * @return the user's response, or null if they chose not to respond
	 */
	String askUser(String question) throws InterruptedException;

	/**
	 * Requests the sudo password from the user for the given server.
	 *
	 * @param server       the server name
	 * @param prompt       the prompt message explaining why the password is requested
	 * @param errorMessage an optional error message (e.g. if the previous attempt failed) or null
	 * @return the password entered by the user, or null if cancelled
	 */
	String askPassword(String server, String prompt, String errorMessage) throws InterruptedException;
}
