package dev.saul4j;

import dev.saul4j.internal.JsonCodec;
import java.util.List;
import java.util.Map;

/** Wire methods implemented by the generated adapter interface. */
public interface SaulTypedMachine<S> {
    /** Preserves declared map order while serializing the wire object. */
    static Map<String, Object> orderedWireObject(Map<String, Object> entries) {
        return JsonCodec.orderedObject(entries);
    }

    default SaulContractDescriptor contractDescriptor() { return null; }

    String machineName();
    SaulTransition<S> invokeInit(List<?> args, SaulReplayScope scope) throws Throwable;
    SaulTransition<S> invokeAction(S subject, String action, List<?> args) throws Throwable;
    Map<String, Object> snapshot(S subject) throws Throwable;
}
