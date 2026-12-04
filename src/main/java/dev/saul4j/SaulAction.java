package dev.saul4j;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Binds a Java method to a .saul action variant. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface SaulAction {
    String value() default "";
    /** Treat a false return as a rejected transition. */
    boolean rejectOnFalse() default false;
    /** Treat Optional.empty() as a rejected transition. */
    boolean rejectOnEmpty() default false;
}
