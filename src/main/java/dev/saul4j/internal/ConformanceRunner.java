package dev.saul4j.internal;

import dev.saul4j.SaulConformanceException;
import dev.saul4j.SaulCoverageException;
import dev.saul4j.SaulCoverageReport;
import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulVerificationException;
import dev.saul4j.SaulViolation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

public final class ConformanceRunner {
    private static final int NORMAL_REPLAY = 0;
    private final NativeBackend backend;
    private final ReplayBinding adapter;

    public ConformanceRunner(NativeBackend backend, MachineAdapter adapter) {
        this(backend, (ReplayBinding) adapter);
    }

    public ConformanceRunner(NativeBackend backend, ReplayBinding adapter) {
        this.backend = Objects.requireNonNull(backend);
        this.adapter = Objects.requireNonNull(adapter);
    }

    public void verify(String lawsName, byte[] laws, String proofName, byte[] proof,
                       String machine, long seed, int traces, int maxSteps) {
        verifyWithCoverage(lawsName, laws, proofName, proof, machine, seed, traces, maxSteps, List.of());
    }

    public SaulCoverageReport verifyWithCoverage(String lawsName, byte[] laws, String proofName, byte[] proof,
                                                 String machine, long seed, int traces, int maxSteps,
                                                 List<String> required) {
        RunResult result = run(lawsName, laws, proofName, proof, machine, seed, traces, maxSteps, null, required);
        if (result.failure != null) throw result.failure;
        if (!result.coverage.requirementsMet()) throw new SaulCoverageException(result.coverage);
        return result.coverage;
    }

    public SaulViolation assertViolation(String lawsName, byte[] laws, String proofName, byte[] proof,
                                        String machine, long seed, int traces, int maxSteps,
                                        Predicate<SaulViolation.Identity> expected) {
        return run(lawsName, laws, proofName, proof, machine, seed,
                traces, maxSteps, Objects.requireNonNull(expected), List.of()).failure.getViolation();
    }

    private RunResult run(String lawsName, byte[] laws, String proofName, byte[] proof,
                          String machine, long seed, int traces, int maxSteps,
                          Predicate<SaulViolation.Identity> expected, List<String> required) {
        long bundle = backend.bundleCompile(bytes(lawsName), laws, bytes(proofName), proof);
        if (bundle == 0) throw new SaulVerificationException("libsaul could not allocate a contract bundle");
        long coverage = 0;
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
            if (expected == null) {
                coverage = backend.coverageStart(bundle, machineName);
                if (coverage == 0) throw new SaulVerificationException("libsaul could not start a coverage run");
            }
            SaulConformanceException unexpected = null;
            for (Object value : array(batch.get("traces"))) {
                Map<String, Object> trace = object(value);
                Divergence failure = replay(bundle, machineName, trace, coverage);
                if (failure == null) continue;
                SaulViolation.Identity identity = failure.identity(machine);
                if (expected == null || expected.test(identity)) {
                    return new RunResult(shrink(bundle, machineName, seed, trace, failure, identity), null);
                }
                if (unexpected == null || failure.getSuppressed().length != 0) {
                    unexpected = conformanceException(machine, seed, trace, trace, failure, failure);
                }
                if (failure.getSuppressed().length != 0) break;
            }
            if (expected != null) {
                if (unexpected != null) {
                    throw new AssertionError("Expected a matching Saul violation but observed "
                            + unexpected.getViolation().getIdentity(), unexpected);
                }
                throw new AssertionError("Expected a matching Saul violation but every replay conformed");
            }
            Map<String, Object> report = replayResponse("report coverage",
                    backend.coverageReportRequired(coverage, JsonCodec.write(required)));
            return new RunResult(null, new SaulCoverageReport(report));
        } catch (ReplayCleanupFailure cleanupFailure) {
            SaulVerificationException error = new SaulVerificationException("Saul replay cleanup failed");
            error.initCause(cleanupFailure.getCause());
            throw error;
        } finally {
            try {
                if (coverage != 0) backend.coverageFree(coverage);
            } finally {
                backend.bundleFree(bundle);
            }
        }
    }

    private SaulConformanceException shrink(long bundle, byte[] machineName, long seed, Map<String, Object> trace,
                                            Divergence original, SaulViolation.Identity identity) {
        Divergence failure = original;
        Map<String, Object> best = trace;
        long shrinker = failure.getSuppressed().length == 0
                ? backend.shrinkerStart(bundle, machineName, JsonCodec.write(trace)) : 0;
        if (shrinker != 0) {
            try {
                for (;;) {
                    byte[] proposal = backend.shrinkerNext(shrinker);
                    if (proposal.length == 0) break;
                    Map<String, Object> proposalTrace = object(JsonCodec.parse(proposal));
                    if (proposalTrace.containsKey("error")) break;
                    Divergence candidate = replayCandidate(bundle, machineName, proposalTrace);
                    boolean reproduces = candidate != null && identity.equals(candidate.identity(identity.getMachine()));
                    backend.shrinkerReport(shrinker, reproduces);
                    if (reproduces) {
                        best = proposalTrace;
                        failure = candidate;
                    }
                }
            } catch (ReplayCleanupFailure cleanupFailure) {
                failure.addSuppressed(cleanupFailure.getCause());
                for (Throwable extra : cleanupFailure.getSuppressed()) failure.addSuppressed(extra);
            } finally {
                backend.shrinkerFree(shrinker);
            }
        }
        return conformanceException(identity.getMachine(), seed, trace, best, original, failure);
    }

    private static SaulConformanceException conformanceException(String machine, long seed, Map<String, Object> trace,
                                                                 Map<String, Object> best, Divergence original,
                                                                 Divergence failure) {
        SaulViolation.Evidence originalEvidence = original.evidence();
        SaulViolation violation = new SaulViolation(seed, machine, trace, best, originalEvidence,
                original == failure ? originalEvidence : failure.evidence(), List.of(failure.getSuppressed()));
        SaulConformanceException error = new SaulConformanceException(
                "Java conformance diverged at " + failure.location
                + "\nTrace: " + JsonCodec.writeString(best)
                + "\nExpected: " + JsonCodec.writeString(failure.verdict.get("expected"))
                + "\nActual: " + JsonCodec.writeString(failure.verdict.get("actual"))
                + "\nVerdict: " + JsonCodec.writeString(failure.verdict), failure.getCause(), violation);
        for (Throwable cleanupFailure : failure.getSuppressed()) error.addSuppressed(cleanupFailure);
        return error;
    }

    private Divergence replayCandidate(long bundle, byte[] machine, Map<String, Object> trace) {
        Divergence candidate = replay(bundle, machine, trace, 0);
        if (candidate != null && candidate.getSuppressed().length > 0) {
            Throwable[] failures = candidate.getSuppressed();
            ReplayCleanupFailure cleanup = new ReplayCleanupFailure(failures[0]);
            for (int i = 1; i < failures.length; ++i) cleanup.addSuppressed(failures[i]);
            throw cleanup;
        }
        return candidate;
    }

    private Divergence replay(long bundle, byte[] machine, Map<String, Object> trace, long coverage) {
        long replay = coverage == 0 ? backend.replayStart(bundle, machine) : backend.replayStartCovered(coverage, NORMAL_REPLAY);
        if (replay == 0) throw new SaulVerificationException("libsaul could not start a replay session");
        boolean replayCompleted = false;
        try (AutoCloseable session = () -> backend.replayFree(replay);
             SaulReplayScope scope = new SaulReplayScope(
                     field -> replayResponse("read world field " + field,
                             backend.replayWorldRead(replay, bytes(field))).get("value"),
                     (name, arguments) -> replayResponse("invoke effect " + name,
                             backend.replayCallEffect(replay,
                                     JsonCodec.write(Map.of("name", name, "args", List.of(arguments))))).get("result"))) {
            Divergence failure = replayTrace(replay, trace, scope);
            replayCompleted = true;
            if (failure != null) throw failure;
            return null;
        } catch (Divergence failure) {
            return failure;
        } catch (Throwable failure) {
            if (!replayCompleted) {
                if (failure instanceof RuntimeException) throw (RuntimeException) failure;
                if (failure instanceof Error) throw (Error) failure;
            }
            throw new ReplayCleanupFailure(failure);
        }
    }

    private Divergence replayTrace(long replay, Map<String, Object> trace, SaulReplayScope scope) {
        List<?> args = array(trace.get("init_args"));
        Map<String, Object> started = replayResponse("begin init",
                backend.replayBeginInit(replay, JsonCodec.write(args)));
        List<String> fields = new ArrayList<>();
        for (Object field : array(started.get("state_fields"))) {
            fields.add((String) field);
        }
        MachineAdapter.StepResult actual;
        byte[] observation;
        try {
            actual = adapter.initialize(args, scope);
            observation = adapter.observation(actual, null, fields);
        } catch (Throwable crash) {
            return finishInit(replay, JsonCodec.write(Map.of("status", "host_crash")), crash);
        }
        Divergence mismatch = finishInit(replay, observation, actual.getCause());
        if (mismatch != null || !actual.isAccepted()) return mismatch;
        Object subject = actual.getState();

        int index = 0;
        for (Object value : array(trace.get("steps"))) {
            Map<String, Object> step = object(value);
            Map<String, Object> action = object(step.get("action"));
            String name = (String) action.get("name");
            String location = "step " + (++index) + " (" + name + ")";
            if (Boolean.TRUE.equals(step.get("environment"))) {
                replayResponse("apply environment " + location, backend.replayApplyEnvironment(replay, JsonCodec.write(action)));
                continue;
            }
            List<?> actionArgs = array(action.get("args"));
            replayResponse("begin " + location, backend.replayBeginAction(replay, JsonCodec.write(action)));
            try {
                actual = adapter.step(subject, name, actionArgs);
                observation = adapter.observation(actual, subject, fields);
            } catch (Throwable crash) {
                return finishAction(replay, location, JsonCodec.write(Map.of("status", "host_crash")), crash);
            }
            mismatch = finishAction(replay, location, observation, actual.getCause());
            if (mismatch != null) return mismatch;
            if (actual.isAccepted()) subject = actual.getState();
        }
        return null;
    }

    private Divergence finishInit(long replay, byte[] observation, Throwable cause) {
        return verdict("init", backend.replayFinishInit(replay, observation), cause);
    }

    private Divergence finishAction(long replay, String location, byte[] observation, Throwable cause) {
        return verdict(location, backend.replayFinishAction(replay, observation), cause);
    }

    private static Divergence verdict(String location, byte[] response, Throwable cause) {
        Map<String, Object> verdict = replayResponse("finish " + location, response);
        return "matched".equals(verdict.get("kind")) ? null : new Divergence(location, verdict, cause);
    }

    private static Map<String, Object> replayResponse(String operation, byte[] response) {
        if (response == null || response.length == 0) {
            throw new SaulVerificationException("Native replay failed during " + operation + ": empty response");
        }
        Map<String, Object> result = object(JsonCodec.parse(response));
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            throw new SaulVerificationException("Native replay failed during " + operation + ": "
                    + JsonCodec.writeString(result));
        }
        return result;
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

    private static final class ReplayCleanupFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ReplayCleanupFailure(Throwable cause) {
            super(cause);
        }
    }

    private static final class RunResult {
        final SaulConformanceException failure;
        final SaulCoverageReport coverage;

        RunResult(SaulConformanceException failure, SaulCoverageReport coverage) {
            this.failure = failure;
            this.coverage = coverage;
        }
    }

    private static final class Divergence extends Exception {
        private static final long serialVersionUID = 1L;
        final String location;
        final Map<String, Object> verdict;

        Divergence(String location, Map<String, Object> verdict, Throwable cause) {
            super(null, cause, true, false);
            this.location = location;
            this.verdict = verdict;
        }

        SaulViolation.Evidence evidence() {
            return new SaulViolation.Evidence(location, verdict, getCause());
        }

        SaulViolation.Identity identity(String machine) {
            return SaulViolation.Identity.fromVerdict(machine, verdict, getCause());
        }
    }
}
