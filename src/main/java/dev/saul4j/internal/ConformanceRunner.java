package dev.saul4j.internal;

import dev.saul4j.SaulConformanceException;
import dev.saul4j.SaulCoverageException;
import dev.saul4j.SaulCoverageReport;
import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulVerificationException;
import dev.saul4j.SaulViolation;
import dev.saul4j.SaulWitnessOptions;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

public final class ConformanceRunner {
    private static final int NORMAL_REPLAY = 0;
    private static final int WITNESS_REPLAY = 1;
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
        verifyWithCoverage(lawsName, laws, proofName, proof, machine, seed, traces, maxSteps, List.of(), null);
    }

    public SaulCoverageReport verifyWithCoverage(String lawsName, byte[] laws, String proofName, byte[] proof,
                                                 String machine, long seed, int traces, int maxSteps,
                                                 List<String> required, SaulWitnessOptions options) {
        RunResult result = run(lawsName, laws, proofName, proof, machine, seed, traces, maxSteps, null, required, options);
        if (result.failure != null) throw result.failure;
        if (!result.coverage.requirementsMet()) throw new SaulCoverageException(result.coverage);
        return result.coverage;
    }

    public SaulViolation assertViolation(String lawsName, byte[] laws, String proofName, byte[] proof,
                                        String machine, long seed, int traces, int maxSteps,
                                        Predicate<SaulViolation.Identity> expected, SaulWitnessOptions saved) {
        return assertViolation(lawsName, laws, proofName, proof, machine, seed, traces, maxSteps, expected, List.of(), saved);
    }

    public SaulViolation assertViolation(String lawsName, byte[] laws, String proofName, byte[] proof,
                                        String machine, long seed, int traces, int maxSteps,
                                        Predicate<SaulViolation.Identity> expected, List<String> required, SaulWitnessOptions saved) {
        return run(lawsName, laws, proofName, proof, machine, seed,
                traces, maxSteps, Objects.requireNonNull(expected), required, saved).failure.getViolation();
    }

    private RunResult run(String lawsName, byte[] laws, String proofName, byte[] proof,
                          String machine, long seed, int traces, int maxSteps,
                          Predicate<SaulViolation.Identity> expected, List<String> required, SaulWitnessOptions options) {
        long bundle = backend.bundleCompile(bytes(lawsName), laws, bytes(proofName), proof);
        if (bundle == 0) throw new SaulVerificationException("libsaul could not allocate a contract bundle");
        long coverage = 0;
        try {
            Map<String, Object> verification = object(JsonCodec.parse(backend.bundleVerify(bundle)));
            if (!Boolean.TRUE.equals(verification.get("ok"))) {
                throw new SaulVerificationException(formatVerification(verification));
            }
            byte[] machineName = bytes(machine);
            if (expected == null || options != null) {
                coverage = backend.coverageStart(bundle, machineName);
                if (coverage == 0) throw new SaulVerificationException("libsaul could not start a coverage run");
            }
            WitnessRun witnesses = options == null ? null
                    : new WitnessRun(bundle, machine, machineName, coverage, seed, required, options);
            SaulConformanceException unexpected = null;
            if (witnesses != null) {
                SaulConformanceException failure = witnesses.replaySavedAndSearch(expected);
                if (failure != null) return new RunResult(failure, null);
                unexpected = witnesses.unexpected;
            }

            boolean replayOnly = options != null && options.isReplayOnly();
            Map<String, Object> batch = replayOnly ? Map.of("traces", List.of()) : object(JsonCodec.parse(
                    backend.machineGenerateTraces(bundle, machineName, seed, traces, maxSteps)));
            if (batch.containsKey("error")) {
                throw new SaulVerificationException("Trace generation failed: " + JsonCodec.writeString(batch));
            }
            boolean incremental = Boolean.TRUE.equals(batch.get("incremental"));
            int ordinal = 0;
            for (Object value : array(batch.get("traces"))) {
                Map<String, Object> trace = object(value);
                Long actionSeed = incremental ? seed + ordinal * (maxSteps + 1L) : null;
                ordinal++;
                Divergence failure = replay(bundle, machineName, trace, coverage, NORMAL_REPLAY, actionSeed, maxSteps);
                if (failure == null) continue;
                SaulViolation.Identity identity = failure.identity(machine);
                if (expected == null || expected.test(identity)) {
                    return new RunResult(shrink(bundle, machineName, seed, failure.trace, failure, identity), null);
                }
                if (unexpected == null || failure.getSuppressed().length != 0) {
                    unexpected = conformanceException(machine, seed, failure.trace, failure.trace, failure, failure);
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
            Map<String, Object> report = coverageReport(coverage, required);
            if (witnesses != null) witnesses.publish(report);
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
                        best = candidate.trace;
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
        Divergence candidate = replay(bundle, machine, trace, 0, NORMAL_REPLAY, null, 0);
        if (candidate != null && candidate.getSuppressed().length > 0) {
            Throwable[] failures = candidate.getSuppressed();
            ReplayCleanupFailure cleanup = new ReplayCleanupFailure(failures[0]);
            for (int i = 1; i < failures.length; ++i) cleanup.addSuppressed(failures[i]);
            throw cleanup;
        }
        return candidate;
    }

    private Divergence replay(long bundle, byte[] machine, Map<String, Object> trace, long coverage, int purpose,
                              Long actionSeed, int maxSteps) {
        long replay = coverage == 0 ? backend.replayStart(bundle, machine) : backend.replayStartCovered(coverage, purpose);
        if (replay == 0) throw new SaulVerificationException("libsaul could not start a replay session");
        boolean replayCompleted = false;
        try (AutoCloseable session = () -> backend.replayFree(replay);
             SaulReplayScope scope = new SaulReplayScope(
                     field -> replayResponse("read world field " + field,
                             backend.replayWorldRead(replay, bytes(field))).get("value"),
                     (name, arguments) -> replayResponse("invoke effect " + name,
                             backend.replayCallEffect(replay,
                                     JsonCodec.write(Map.of("name", name, "args", List.of(arguments))))).get("result"))) {
            Divergence failure = replayTrace(replay, trace, scope, actionSeed, maxSteps);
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

    private Divergence replayTrace(long replay, Map<String, Object> trace, SaulReplayScope scope,
                                   Long actionSeed, int maxSteps) {
        boolean incremental = actionSeed != null;
        ReplayEvidence evidence = new ReplayEvidence(trace, incremental || Boolean.TRUE.equals(trace.get("incremental")));
        List<?> args = array(trace.get("init_args"));
        Map<String, Object> started = replayResponse("begin init",
                backend.replayBeginInit(replay, JsonCodec.write(args)));
        List<String> fields = new ArrayList<>();
        for (Object field : array(started.get("state_fields"))) fields.add((String) field);

        MachineAdapter.StepResult actual;
        byte[] observation;
        try {
            actual = adapter.initialize(args, scope);
            observation = adapter.observation(actual, null, fields);
        } catch (Throwable crash) {
            return finishInit(replay, evidence, JsonCodec.write(Map.of("status", "host_crash")), crash);
        }
        Divergence mismatch = finishInit(replay, evidence, observation, actual.getCause());
        if (mismatch != null || !actual.isAccepted()) return mismatch;
        Object subject = actual.getState();

        List<?> planned = array(trace.get("steps"));
        int limit = incremental ? maxSteps : planned.size();
        for (int index = 0; index < limit; index++) {
            Map<String, Object> step;
            if (incremental) {
                Map<String, Object> sampled = replayResponse("generate next action", backend.replayNextAction(replay, actionSeed + index));
                if (sampled.get("action") == null) break;
                step = Boolean.TRUE.equals(sampled.get("environment"))
                        ? Map.of("action", sampled.get("action"), "environment", true)
                        : Map.of("action", sampled.get("action"));
            } else {
                step = object(planned.get(index));
            }
            if (evidence.recordsInputs) evidence.executed.add(step);
            Map<String, Object> action = object(step.get("action"));
            String name = (String) action.get("name");
            String location = "step " + (index + 1) + " (" + name + ")";
            if (Boolean.TRUE.equals(step.get("environment"))) {
                Map<String, Object> result = replayResponse("apply environment " + location,
                        backend.replayApplyEnvironment(replay, JsonCodec.write(action)));
                evidence.observations.add(Map.of("environment", true, "action", action, "verdict", result));
                continue;
            }

            List<?> actionArgs = array(action.get("args"));
            replayResponse("begin " + location, backend.replayBeginAction(replay, JsonCodec.write(action)));
            try {
                actual = adapter.step(subject, name, actionArgs);
                observation = adapter.observation(actual, subject, fields);
            } catch (Throwable crash) {
                return finishAction(replay, evidence, action, location, JsonCodec.write(Map.of("status", "host_crash")), crash);
            }
            mismatch = finishAction(replay, evidence, action, location, observation, actual.getCause());
            if (mismatch != null) return mismatch;
            if (actual.isAccepted()) subject = actual.getState();
        }
        return null;
    }

    private Divergence finishInit(long replay, ReplayEvidence evidence, byte[] observation, Throwable cause) {
        return recordVerdict(evidence, null, "init", observation, backend.replayFinishInit(replay, observation), cause);
    }

    private Divergence finishAction(long replay, ReplayEvidence evidence, Map<String, Object> action,
                                    String location, byte[] observation, Throwable cause) {
        return recordVerdict(evidence, action, location, observation, backend.replayFinishAction(replay, observation), cause);
    }

    private static Divergence recordVerdict(ReplayEvidence evidence, Map<String, Object> action,
                                             String location, byte[] observation, byte[] response, Throwable cause) {
        Map<String, Object> verdict = replayResponse("finish " + location, response);
        if (action == null) {
            evidence.trace.put("init_observation", JsonCodec.parse(observation));
            evidence.trace.put("init_verdict", verdict);
        } else {
            evidence.observations.add(Map.of("action", action, "observation", JsonCodec.parse(observation), "verdict", verdict));
            if (verdict.containsKey("choice_paths")) {
                evidence.recordChoices((String) action.get("name"), verdict.get("choice_paths"));
            }
        }
        return "matched".equals(verdict.get("kind")) ? null : new Divergence(location, verdict, cause, evidence);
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

    private Map<String, Object> coverageReport(long coverage, List<String> required) {
        return replayResponse("report coverage", backend.coverageReportRequired(coverage, JsonCodec.write(required)));
    }

    private final class WitnessRun {
        final long bundle;
        final String machine;
        final byte[] machineName;
        final long coverage;
        final long seed;
        final List<String> required;
        final SaulWitnessOptions options;
        final String contractId;
        final Set<String> attempted = new HashSet<>();
        final Map<String, Map<String, Object>> saved = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> observed = new LinkedHashMap<>();
        final List<String> diagnostics = new ArrayList<>();
        Map<String, Object> search = Map.of();
        SaulCoverageReport current;
        SaulConformanceException unexpected;

        WitnessRun(long bundle, String machine, byte[] machineName, long coverage, long seed,
                   List<String> required, SaulWitnessOptions options) {
            this.bundle = bundle;
            this.machine = machine;
            this.machineName = machineName;
            this.coverage = coverage;
            this.seed = seed;
            this.required = required;
            this.options = options;
            this.current = new SaulCoverageReport(coverageReport(coverage, required));
            this.contractId = current.getContractId();
        }

        SaulConformanceException replaySavedAndSearch(Predicate<SaulViolation.Identity> expected) {
            List<Map<String, Object>> entries = WitnessFile.read(options.getPath(), machine, contractId, diagnostics, options.isReplayOnly());
            if (options.isReplayOnly() && !diagnostics.isEmpty()) throw new SaulVerificationException(diagnostics.get(0));
            if (options.isReplayOnly()) {
                if (entries.isEmpty()) throw new SaulVerificationException("Empty witness entries in " + options.getPath());
                if (!required.isEmpty()) {
                    entries = entries.stream().filter(entry -> required.contains(entry.get("target")))
                            .collect(java.util.stream.Collectors.toList());
                }
                if (entries.isEmpty()) throw new SaulVerificationException(
                        "No applicable witness entries for " + machine + " and " + required);
                for (Map<String, Object> entry : entries) {
                    replayResponse("validate witness " + options.getPath() + " for target " + entry.get("target"),
                            backend.machineValidateTrace(bundle, machineName, JsonCodec.write(witnessInputs(entry))));
                }
            }
            for (Map<String, Object> entry : entries) {
                saved.putIfAbsent((String) entry.get("target"), entry);
                SaulConformanceException failure = attempt(witnessInputs(entry));
                if (failure == null) continue;
                if (expected == null || expected.test(failure.getViolation().getIdentity())) return failure;
                if (unexpected == null) unexpected = failure;
            }
            if (options.isReplayOnly()) return null;
            if (expected != null) return null;
            List<String> outstanding = new ArrayList<>();
            for (Map<String, Object> requirement : current.getRequirements()) {
                if ("unhit".equals(requirement.get("status"))) outstanding.add((String) requirement.get("name"));
            }
            if (outstanding.isEmpty()) return null;

            search = replayResponse("search coverage witnesses", backend.coverageSearch(coverage, JsonCodec.write(Map.of(
                    "targets", outstanding, "depth", options.getDepth(), "states", options.getStates(), "inputs", options.getInputs()))));
            if (!contractId.equals(search.get("contract_id")) || !machine.equals(search.get("machine"))) {
                throw new SaulVerificationException("libsaul returned witnesses for a different contract");
            }
            for (Object value : array(search.get("targets"))) {
                Map<String, Object> target = object(value);
                if (!"found".equals(target.get("status")) || observed.containsKey(target.get("name"))) continue;
                SaulConformanceException failure = attempt(object(target.get("witness")));
                if (failure != null) return failure;
            }
            return null;
        }

        private Map<String, Object> witnessInputs(Map<String, Object> entry) {
            return Map.of("init_args", entry.get("init_args"), "steps", entry.get("steps"));
        }

        private SaulConformanceException attempt(Map<String, Object> trace) {
            if (!attempted.add(JsonCodec.writeString(trace))) return null;
            Divergence failure = replay(bundle, machineName, trace, coverage, WITNESS_REPLAY, null, 0);
            if (failure != null) return shrink(bundle, machineName, seed, failure.trace, failure, failure.identity(machine));
            SaulCoverageReport previous = current;
            current = new SaulCoverageReport(coverageReport(coverage, required));
            List<Map<String, Object>> actual = current.getTargets();
            List<Map<String, Object>> prior = previous.getTargets();
            boolean hit = false;
            for (int i = 0; i < actual.size(); ++i) {
                Map<String, Object> target = actual.get(i);
                if (target.get("count").equals(prior.get(i).get("count"))) continue;
                hit = true;
                String name = (String) target.get("name");
                observed.putIfAbsent(name, Map.of("target", name, "init_args", trace.get("init_args"), "steps", trace.get("steps")));
            }
            if (!hit) diagnostics.add("Witness replay hit no coverage targets");
            return null;
        }

        void publish(Map<String, Object> report) {
            Map<String, Map<String, Object>> refreshed = new LinkedHashMap<>(saved);
            refreshed.putAll(observed);
            if (!options.isReplayOnly() && !refreshed.equals(saved)) {
                WitnessFile.write(options.getPath(), machine, contractId, new ArrayList<>(refreshed.values()));
            }
            report.put("witness_search", search);
            report.put("witness_diagnostics", diagnostics);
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

    private static final class ReplayEvidence {
        final Map<String, Object> trace;
        final boolean recordsInputs;
        final List<Map<String, Object>> executed = new ArrayList<>();
        final List<Map<String, Object>> observations = new ArrayList<>();
        final Map<String, List<Object>> choices = new LinkedHashMap<>();

        void recordChoices(String action, Object paths) {
            List<Object> encountered = choices.computeIfAbsent(action, unused -> new ArrayList<>());
            if (!encountered.contains(paths)) encountered.add(paths);
        }

        ReplayEvidence(Map<String, Object> trace, boolean incremental) {
            this.trace = new LinkedHashMap<>(trace);
            this.recordsInputs = incremental;
            this.trace.put("observations", observations);
            if (incremental) {
                this.trace.put("incremental", true);
                this.trace.put("steps", executed);
            }
        }
    }

    private static final class Divergence extends Exception {
        private static final long serialVersionUID = 1L;
        final String location;
        final Map<String, Object> verdict;
        final Map<String, Object> trace;
        final Map<String, Object> choices;

        Divergence(String location, Map<String, Object> verdict, Throwable cause, ReplayEvidence evidence) {
            super(null, cause, true, false);
            this.location = location;
            this.verdict = verdict;
            this.trace = evidence.trace;
            this.choices = new LinkedHashMap<>(evidence.choices);
        }

        SaulViolation.Evidence evidence() {
            return new SaulViolation.Evidence(location, verdict, getCause(), choices);
        }

        SaulViolation.Identity identity(String machine) {
            return SaulViolation.Identity.fromVerdict(machine, verdict, getCause(), choices);
        }
    }
}
