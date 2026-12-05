package dev.saul4j.internal.verify;

import dev.saul4j.SaulVerificationException;
import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.MachineAdapter.StepResult;
import dev.saul4j.internal.NativeBackend;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Owns a verified native bundle and creates independent concrete comparisons. */
public final class TransitionOracle implements AutoCloseable {
    private final NativeBackend backend;
    private final byte[] machine;
    private final Map<String, Object> description;
    private final VerificationSubject subject;
    private final Set<Replay> active = new LinkedHashSet<>();
    private long bundle;

    public TransitionOracle(NativeBackend backend, String lawsName, byte[] laws, String proofName, byte[] proof,
                            String machine, Class<?> subjectType, Class<?> bindingType) {
        this.backend = backend;
        this.machine = bytes(machine);
        long handle = backend.bundleCompile(bytes(lawsName), laws, bytes(proofName), proof);
        if (handle == 0) throw new SaulVerificationException("libsaul could not allocate a contract bundle");
        try {
            Map<String, Object> verification = object(JsonCodec.parse(backend.bundleVerify(handle)));
            if (!Boolean.TRUE.equals(verification.get("ok"))) {
                throw new SaulVerificationException(ConformanceRunner.formatVerification(verification));
            }
            description = immutableObject(ConformanceRunner.replayResponse("describe verified machine",
                    backend.machineDescribe(handle, this.machine)));
            subject = VerificationSubject.resolve(subjectType, bindingType, description);
            bundle = handle;
        } finally {
            if (bundle == 0) backend.bundleFree(handle);
        }
    }

    NativeBackend backend() { requireOpen(); return backend; }

    public String machine() { return (String) description.get("machine"); }
    public Map<String, Object> description() { return description; }
    public VerificationSubject subject() { return subject; }

    public Map<String, Object> exportObligations() {
        requireOpen();
        return ObligationExport.load(backend, bundle, machine);
    }

    Map<String, Object> modelStep(Map<String, Object> state, String action, List<?> args) {
        requireOpen();
        Map<String, Object> result = object(JsonCodec.parse(backend.machineStep(bundle, machine,
                JsonCodec.write(state), JsonCodec.write(Map.of("name", action, "args", args)))));
        if (!result.containsKey("status")) throw new IllegalArgumentException("native model step: " + result);
        if ("rejected".equals(result.get("status"))) result.putIfAbsent("state", state);
        return result;
    }

    public Replay newReplay() {
        requireOpen();
        long handle = backend.replayStart(bundle, machine);
        if (handle == 0) throw new SaulVerificationException("libsaul could not start a replay");
        Replay replay = new Replay(handle);
        active.add(replay);
        return replay;
    }

    public String contractId() {
        requireOpen();
        long coverage = backend.coverageStart(bundle, machine);
        if (coverage == 0) throw new SaulVerificationException("libsaul could not start a coverage run");
        try {
            return (String) ConformanceRunner.replayResponse("report coverage",
                    backend.coverageReportRequired(coverage, JsonCodec.write(List.of()))).get("contract_id");
        } finally {
            backend.coverageFree(coverage);
        }
    }

    private void requireOpen() {
        if (bundle == 0) throw new IllegalStateException("Transition oracle is closed");
    }

    @Override
    public void close() {
        if (bundle == 0) return;
        for (Replay replay : new ArrayList<>(active)) replay.close();
        backend.bundleFree(bundle);
        bundle = 0;
    }

    public final class Replay implements AutoCloseable {
        private long handle;
        private List<String> fields;
        private Object current;
        private boolean ready;

        private Replay(long handle) {
            this.handle = handle;
        }

        public Object subject() { return current; }

        public Result initialize(List<?> args) {
            requireOpen();
            if (fields != null) throw new IllegalStateException("Replay already initialized");
            byte[] encoded = JsonCodec.write(args);
            Map<String, Object> started = ConformanceRunner.replayResponse("begin init",
                    backend.replayBeginInit(handle, encoded));
            List<String> projected = new ArrayList<>();
            for (Object field : (List<?>) started.get("state_fields")) projected.add((String) field);
            fields = List.copyOf(projected);
            return compare(null, args);
        }

        public Result step(String action, List<?> args) {
            requireOpen();
            if (!ready) throw new IllegalStateException("Replay requires matched, accepted initialization and matched prior steps");
            byte[] encoded = JsonCodec.write(Map.of("name", action, "args", args));
            ConformanceRunner.replayResponse("begin action " + action, backend.replayBeginAction(handle, encoded));
            return compare(action, args);
        }

        private Result compare(String action, List<?> args) {
            boolean init = action == null;
            ready = false;
            StepResult result = null;
            byte[] observation;
            Throwable cause;
            try {
                result = init ? subject.initialize(args, null) : subject.step(current, action, args);
                observation = subject.observation(result, current, fields);
                cause = result.getCause();
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError) throw (VirtualMachineError) failure;
                if (failure instanceof ThreadDeath) throw (ThreadDeath) failure;
                observation = JsonCodec.write(Map.of("status", "host_crash"));
                cause = failure;
            }
            String operation = init ? "finish init" : "finish action " + action;
            byte[] response = finish(init, observation);
            Map<String, Object> verdict = object(JsonCodec.parse(response));
            Object error = verdict.get("error");
            if ("InvalidValue".equals(error) || "NumericOutOfBounds".equals(error)) {
                Map<String, Object> invalid = new LinkedHashMap<>(ConformanceRunner.replayResponse(operation,
                        finish(init, JsonCodec.write(Map.of("status", "host_crash")))));
                invalid.put("kind", "invalid_observation");
                invalid.put("error", error);
                verdict = invalid;
            } else {
                verdict = ConformanceRunner.replayResponse(operation, response);
            }
            Result compared = new Result(object(JsonCodec.parse(observation)), verdict, cause);
            if (compared.matched() && compared.accepted()) current = result.getState();
            ready = compared.matched() && (!init || compared.accepted());
            return compared;
        }

        private byte[] finish(boolean init, byte[] observation) {
            return init ? backend.replayFinishInit(handle, observation) : backend.replayFinishAction(handle, observation);
        }

        private void requireOpen() {
            if (handle == 0) throw new IllegalStateException("Replay is closed");
        }

        @Override
        public void close() {
            if (handle == 0) return;
            backend.replayFree(handle);
            handle = 0;
            active.remove(this);
        }
    }

    public static final class Result {
        private final Map<String, Object> observation;
        private final Map<String, Object> verdict;
        private final Throwable cause;

        private Result(Map<String, Object> observation, Map<String, Object> verdict, Throwable cause) {
            this.observation = Map.copyOf(observation);
            this.verdict = Collections.unmodifiableMap(new LinkedHashMap<>(verdict));
            this.cause = cause;
        }

        public boolean matched() { return "matched".equals(verdict.get("kind")); }
        public boolean accepted() { return "accepted".equals(observation.get("status")); }
        public Map<String, Object> observation() { return observation; }
        public Map<String, Object> verdict() { return verdict; }
        public Throwable cause() { return cause; }

        public Map<String, Object> modelState() {
            Object projected = observation.get("state");
            return matched() && projected instanceof Map<?, ?> ? Map.copyOf(object(projected)) : null;
        }
    }

    private static Map<String, Object> immutableObject(Map<String, Object> data) {
        Map<String, Object> copy = new LinkedHashMap<>();
        data.forEach((key, value) -> copy.put(key, immutableValue(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?>) return immutableObject(object(value));
        if (value instanceof List<?>) {
            List<Object> copy = new ArrayList<>();
            for (Object element : (List<?>) value) copy.add(immutableValue(element));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private static byte[] bytes(String value) {
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }
}
