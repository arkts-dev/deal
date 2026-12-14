package deal.run;

/** An operational error: missing directory, unknown export, unusable arguments. */
public final class RunError extends RuntimeException {
    public RunError(String message) { super(message); }
}
