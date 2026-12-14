package deal.run;

/**
 * The outcome of one {@code deal run} evaluation: a value on success, or a
 * typed failure with its source position. Operational errors (missing
 * directory, unknown export, unusable arguments) are not results; they are
 * thrown as {@link RunError}.
 */
public sealed interface RunResult {

    /** A successful call: the printed value and its source line, when known. */
    record Value(String rendered, SourceLine source) implements RunResult {}

    /** A DEAL failure the call raised (typed failure verdict): the failure's code,
     * message and the source line that produced it. */
    record Failure(String code, String message, SourceLine source) implements RunResult {}

    /** One source position, when the map sidecar names it. */
    record SourceLine(String file, int line, String text) {
        public static final SourceLine NONE = new SourceLine("", 0, "");
    }
}
