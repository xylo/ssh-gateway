package de.endrullis.sshgateway.mcp;

import de.endrullis.sshgateway.mcp.Jobs.State;
import de.endrullis.sshgateway.review.ReviewService;

/**
 * Wraps a {@link ReviewService} and updates the state of the current job while a dialog is open, so that
 * Claude can see whether a job waits for the user or is being executed.
 */
final class JobStateReviewService implements ReviewService {
	private final ReviewService delegate;

	JobStateReviewService(ReviewService delegate) {
		this.delegate = delegate;
	}

	@FunctionalInterface
	private interface Dialog<T> {
		T show() throws InterruptedException;
	}

	private static <T> T inState(State state, Dialog<T> dialog) throws InterruptedException {
		Jobs.setState(state);
		try {
			return dialog.show();
		} finally {
			Jobs.setState(State.RUNNING);
		}
	}

	@Override
	public CommandDecision approveCommand(CommandRequest request) throws InterruptedException {
		return inState(State.AWAITING_USER, () -> delegate.approveCommand(request));
	}

	@Override
	public OutputDecision reviewOutput(OutputRequest request) throws InterruptedException {
		return inState(State.AWAITING_OUTPUT_REVIEW, () -> delegate.reviewOutput(request));
	}

	@Override
	public EditDecision approveEdit(EditRequest request) throws InterruptedException {
		return inState(State.AWAITING_USER, () -> delegate.approveEdit(request));
	}

	@Override
	public ElevationDecision approveElevation(ElevationRequest request) throws InterruptedException {
		return inState(State.AWAITING_USER, () -> delegate.approveElevation(request));
	}

	@Override
	public String askUser(String question) throws InterruptedException {
		return inState(State.AWAITING_USER, () -> delegate.askUser(question));
	}

	@Override
	public String askPassword(String server, String prompt, String errorMessage) throws InterruptedException {
		return inState(State.AWAITING_USER, () -> delegate.askPassword(server, prompt, errorMessage));
	}
}
