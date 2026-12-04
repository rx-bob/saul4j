package dev.saul4j;

import java.util.Objects;

/** The result of executing an initialization or action through a generated adapter. */
public final class SaulTransition<S> {
    private final S subject;
    private final String reason;
    private final Throwable cause;

    private SaulTransition(S subject, String reason, Throwable cause) {
        this.subject = subject;
        this.reason = reason;
        this.cause = cause;
    }

    public static <S> SaulTransition<S> accepted(S subject) {
        return new SaulTransition<>(Objects.requireNonNull(subject, "subject"), null, null);
    }

    public static <S> SaulTransition<S> rejected(String reason) {
        return rejected(reason, null);
    }

    public static <S> SaulTransition<S> rejected(String reason, Throwable cause) {
        return new SaulTransition<>(null, Objects.requireNonNull(reason, "reason"), cause);
    }

    public boolean isAccepted() { return subject != null; }
    public S getSubject() { return subject; }
    public String getReason() { return reason; }
    public Throwable getCause() { return cause; }
}
