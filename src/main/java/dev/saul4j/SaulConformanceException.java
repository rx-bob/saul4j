package dev.saul4j;

/** A Java subject diverged from the contract's expected behavior. */
public final class SaulConformanceException extends AssertionError {
    private final SaulViolation violation;

    public SaulConformanceException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public SaulConformanceException(String message, Throwable cause, SaulViolation violation) {
        super(message, cause);
        this.violation = violation;
    }

    /** Returns the replay evidence supplied by the verifier. */
    public SaulViolation getViolation() {
        return violation;
    }
}
