package deal.run;

/** An operational error: missing directory, unknown export, unusable arguments. */
public final class RunError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public RunError(String message) { super(message); }
}
