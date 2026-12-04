package dev.saul4j.internal;

import dev.saul4j.SaulReplayScope;
import dev.saul4j.internal.MachineAdapter.StepResult;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Executes Java subjects and encodes a single observation for each transition. */
public interface ReplayBinding {
    StepResult initialize(List<?> args, SaulReplayScope scope) throws Throwable;
    StepResult step(Object subject, String action, List<?> args) throws Throwable;
    Map<String, Object> state(Object subject, Collection<String> fields) throws Throwable;

    default byte[] observation(StepResult result, Object previous, Collection<String> fields) throws Throwable {
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("status", result.getStatus());
        Object subject = result.isAccepted() ? result.getState() : previous;
        if (subject != null) observation.put("state", state(subject, fields));
        if (result.getPortableReason() != null) observation.put("reason", result.getPortableReason());
        return JsonCodec.write(observation);
    }
}
