package dev.saul4j.internal;

import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulTransition;
import dev.saul4j.SaulTypedMachine;
import dev.saul4j.internal.MachineAdapter.StepResult;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class TypedMachineBinding implements ReplayBinding {
    private final SaulTypedMachine<Object> machine;

    @SuppressWarnings("unchecked")
    public TypedMachineBinding(SaulTypedMachine<?> machine) {
        this.machine = (SaulTypedMachine<Object>) machine;
    }

    @Override public StepResult initialize(List<?> args, SaulReplayScope scope) throws Throwable {
        return result(machine.invokeInit(args, scope));
    }

    @Override public StepResult step(Object subject, String action, List<?> args) throws Throwable {
        return result(machine.invokeAction(subject, action, args));
    }

    @Override public Map<String, Object> state(Object subject, Collection<String> fields) throws Throwable {
        Map<String, Object> state = machine.snapshot(subject);
        if (!state.keySet().equals(Set.copyOf(fields))) {
            throw new IllegalStateException("Generated snapshot fields differ from the verified " + machine.machineName()
                    + " fields. Regenerate the adapter from the current contract.");
        }
        return state;
    }

    private static StepResult result(SaulTransition<?> transition) {
        if (transition.isAccepted()) return StepResult.accepted(transition.getSubject());
        return StepResult.rejected(transition.getReason(), transition.getReason(), transition.getCause());
    }
}
