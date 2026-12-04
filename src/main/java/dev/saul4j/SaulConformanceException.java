package dev.saul4j;

/** A Java subject diverged from the contract's expected behavior. */
public final class SaulConformanceException extends AssertionError {
    public SaulConformanceException(String message, Throwable cause) {
        super(message, cause);
    }
}
