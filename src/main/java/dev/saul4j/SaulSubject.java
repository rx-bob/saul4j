package dev.saul4j;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Java type, field, or parameter as the implementation under test.
 * An initialization factory or constructor may take a trailing {@link SaulReplayScope}.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.PARAMETER, ElementType.METHOD})
public @interface SaulSubject {
    /** Declares the subject type for a factory that returns a wrapper or heterogeneous result. */
    Class<?> subjectType() default Void.class;
}
