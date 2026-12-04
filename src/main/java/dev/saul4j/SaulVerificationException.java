package dev.saul4j;

/** The native verifier rejected the contract or its proof. */
public final class SaulVerificationException extends AssertionError {
    public SaulVerificationException(String message) {
        super(message);
    }
}
