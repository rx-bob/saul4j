package dev.saul4j.internal;

import dev.saul4j.SaulConformanceException;
import dev.saul4j.SaulVerificationException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class ConformanceRunner {
    private final NativeBackend backend;
    private final MachineAdapter adapter;

    public ConformanceRunner(NativeBackend backend, MachineAdapter adapter) {
        this.backend = Objects.requireNonNull(backend);
        this.adapter = Objects.requireNonNull(adapter);
    }

    public void verify(String lawsName, byte[] laws, String proofName, byte[] proof,
                       String machine, long seed, int traces, int maxSteps) {
        long bundle = backend.bundleCompile(bytes(lawsName), laws, bytes(proofName), proof);
        if (bundle == 0) throw new SaulVerificationException("libsaul could not allocate a contract bundle");
        try {
            Map<String, Object> verification = object(JsonCodec.parse(backend.bundleVerify(bundle)));
            if (!Boolean.TRUE.equals(verification.get("ok"))) {
                throw new SaulVerificationException(formatVerification(verification));
            }
            byte[] machineName = bytes(machine);
            Map<String, Object> batch = object(JsonCodec.parse(
                    backend.machineGenerateTraces(bundle, machineName, seed, traces, maxSteps)));
            if (batch.containsKey("error")) {
                throw new SaulVerificationException("Trace generation failed: " + JsonCodec.writeString(batch));
            }
            for (Object value : array(batch.get("traces"))) {
                Map<String, Object> trace = object(value);
                Divergence failure = replay(trace);
                if (failure != null) {
                    throw shrink(bundle, machineName, trace, failure);
                }
            }
        } finally {
            backend.bundleFree(bundle);
        }
    }

    private SaulConformanceException shrink(long bundle, byte[] machine, Map<String, Object> trace,
                                            Divergence failure) {
        Map<String, Object> best = trace;
        long shrinker = backend.shrinkerStart(bundle, machine, JsonCodec.write(trace));
        if (shrinker != 0) {
            try {
                for (;;) {
                    byte[] proposal = backend.shrinkerNext(shrinker);
                    if (proposal.length == 0) break;
                    Map<String, Object> proposalTrace = object(JsonCodec.parse(proposal));
                    if (proposalTrace.containsKey("error")) break;
                    Divergence candidate = replay(proposalTrace);
                    backend.shrinkerReport(shrinker, candidate != null);
                }
                Map<String, Object> candidate = object(JsonCodec.parse(backend.shrinkerBest(shrinker)));
                Divergence shrunk = candidate.containsKey("error") ? null : replay(candidate);
                if (shrunk != null) {
                    best = candidate;
                    failure = shrunk;
                }
            } finally {
                backend.shrinkerFree(shrinker);
            }
        }
        return new SaulConformanceException(
                "Java conformance diverged at " + failure.location
                + "\nTrace: " + JsonCodec.writeString(best)
                + "\nExpected: " + JsonCodec.writeString(failure.expected)
                + "\nActual: " + failure.actual, failure.cause);
    }

    private Divergence replay(Map<String, Object> trace) {
        List<?> args = array(trace.get("init_args"));
        Map<String, Object> expected = object(trace.get("init_result"));
        Object subject;
        try {
            MachineAdapter.StepResult actual = adapter.initialize(args);
            Divergence mismatch = compare("init", expected, actual);
            if (mismatch != null) return mismatch;
            if (!actual.isAccepted()) return null;
            subject = actual.getState();
        } catch (Throwable failure) {
            return Divergence.exception("init", expected, failure);
        }

        int index = 0;
        for (Object value : array(trace.get("steps"))) {
            Map<String, Object> step = object(value);
            Map<String, Object> action = object(step.get("action"));
            expected = object(step.get("expected"));
            String name = (String) action.get("name");
            String location = "step " + (++index) + " (" + name + ")";
            try {
                MachineAdapter.StepResult actual = adapter.step(subject, name, array(action.get("args")));
                Divergence mismatch = compare(location, expected, actual);
                if (mismatch != null) return mismatch;
                if (actual.isAccepted()) subject = actual.getState();
            } catch (Throwable failure) {
                return Divergence.exception(location, expected, failure);
            }
        }
        return null;
    }

    private Divergence compare(String location, Map<String, Object> expected,
                               MachineAdapter.StepResult actual) throws Throwable {
        if (!actual.getStatus().equals(expected.get("status"))) {
            return new Divergence(location, expected,
                    actual.getStatus() + (actual.getReason() == null ? "" : " (" + actual.getReason() + ")"), null);
        }
        if (actual.isAccepted()) {
            Map<String, Object> expectedState = object(expected.get("state"));
            Map<String, Object> actualState = adapter.state(actual.getState(), expectedState.keySet());
            if (!sameValue(expectedState, actualState)) {
                return new Divergence(location, expected, JsonCodec.writeString(actualState), null);
            }
        }
        return null;
    }

    private static boolean sameValue(Object expected, Object actual) {
        if (expected instanceof Number && actual instanceof Number) {
            try {
                return new BigInteger(expected.toString()).equals(new BigInteger(actual.toString()));
            } catch (NumberFormatException nonInteger) {
                return false;
            }
        }
        if (expected instanceof Map<?, ?> && actual instanceof Map<?, ?>) {
            Map<?, ?> left = (Map<?, ?>) expected;
            Map<?, ?> right = (Map<?, ?>) actual;
            if (!left.keySet().equals(right.keySet())) return false;
            for (Object key : left.keySet()) {
                if (!sameValue(left.get(key), right.get(key))) return false;
            }
            return true;
        }
        if (expected instanceof List<?> && actual instanceof List<?>) {
            List<?> left = (List<?>) expected;
            List<?> right = (List<?>) actual;
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); ++i) {
                if (!sameValue(left.get(i), right.get(i))) return false;
            }
            return true;
        }
        return Objects.equals(expected, actual);
    }

    private static String formatVerification(Map<String, Object> verification) {
        Object diagnostics = verification.get("diagnostics");
        if (!(diagnostics instanceof List<?>)) return JsonCodec.writeString(verification);
        StringBuilder text = new StringBuilder("Saul contract verification failed");
        for (Object item : (List<?>) diagnostics) {
            Map<String, Object> diagnostic = object(item);
            text.append('\n');
            if (diagnostic.get("file") != null) {
                text.append(diagnostic.get("file")).append(':')
                    .append(diagnostic.get("line")).append(':')
                    .append(diagnostic.get("column")).append(": ");
            }
            text.append(diagnostic.get("kind")).append(": ").append(diagnostic.get("message"));
            Object goal = diagnostic.get("goal");
            if (goal != null) text.append("\nGoal: ").append(goal);
            Object counterexample = diagnostic.get("counterexample");
            if (counterexample != null) text.append("\nCounterexample: ").append(JsonCodec.writeString(counterexample));
        }
        return text.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("Expected a JSON object");
        return (Map<String, Object>) value;
    }

    private static List<?> array(Object value) {
        if (!(value instanceof List<?>)) throw new IllegalArgumentException("Expected a JSON array");
        return (List<?>) value;
    }

    private static byte[] bytes(String value) {
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Divergence {
        final String location;
        final Map<String, Object> expected;
        final String actual;
        final Throwable cause;

        Divergence(String location, Map<String, Object> expected, String actual, Throwable cause) {
            this.location = location;
            this.expected = expected;
            this.actual = actual;
            this.cause = cause;
        }

        static Divergence exception(String location, Map<String, Object> expected, Throwable cause) {
            return new Divergence(location, expected, cause.toString(), cause);
        }
    }
}
