package dev.saul4j;

/** Reads the current framework-managed world for one replay. */
@FunctionalInterface
public interface SaulWorldView {
    /**
     * Returns the named field in Saul's portable observation representation.
     * The view is invalid once its replay scope closes.
     */
    Object read(String field);
}
