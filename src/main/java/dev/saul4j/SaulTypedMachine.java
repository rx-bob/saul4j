package dev.saul4j;

import java.util.List;
import java.util.Map;

/** Wire methods implemented by the generated adapter interface. */
public interface SaulTypedMachine<S> {
    String machineName();
    SaulTransition<S> invokeInit(List<?> args, SaulReplayScope scope) throws Throwable;
    SaulTransition<S> invokeAction(S subject, String action, List<?> args) throws Throwable;
    Map<String, Object> snapshot(S subject) throws Throwable;
}
