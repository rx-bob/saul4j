package dev.saul4j;

/** Invokes modeled effects from actual service callbacks during an open replay action. */
@FunctionalInterface
public interface SaulWorldEffects {
    /** Sends and receives values in Saul's portable observation representation. */
    Object call(String name, Object... arguments);
}
