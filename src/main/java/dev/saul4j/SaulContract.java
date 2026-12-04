package dev.saul4j;

import dev.saul4j.junit.SaulExtension;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/** Declares a .saul contract and domain exceptions that represent rejection. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@ExtendWith(SaulExtension.class)
public @interface SaulContract {
    /** Explicit laws resource or path. An empty value uses the generated descriptor. */
    String laws() default "";
    /** With explicit laws, an empty proof selects a standalone source. Otherwise it uses the descriptor proof. */
    String proof() default "";
    String machine() default "";
    long seed() default 42L;
    int traces() default 100;
    int maxSteps() default 25;
    /** Named law premises that must be exercised during successful verification. */
    String[] requiredCoverage() default {};
    Class<? extends Throwable>[] rejectedExceptions() default {
        IllegalArgumentException.class,
        IllegalStateException.class
    };

    /** Maps observed domain failures to exact Saul rejection reasons. */
    Rejection[] rejections() default {};

    enum RejectionSource { EXCEPTION, FALSE_RETURN, EMPTY_RETURN }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({})
    @interface Rejection {
        /** The Saul action name. An empty name selects initialization, including factory returns. */
        String action() default "";
        String reason();
        RejectionSource source() default RejectionSource.EXCEPTION;
        Class<? extends Throwable> exception() default Throwable.class;
        /** Optional stable code reported by a SaulRejectionCode exception. */
        String code() default "";
    }
}
