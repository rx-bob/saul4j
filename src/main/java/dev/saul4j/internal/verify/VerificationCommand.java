package dev.saul4j.internal.verify;

import dev.saul4j.SaulVerificationException;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Entry point for Gradle's consumer JVM. */
public final class VerificationCommand {
    private VerificationCommand() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("Expected a request file and report directory");
        List<?> requests = (List<?>) JsonCodec.parse(Files.readAllBytes(Path.of(args[0])));
        Path directory = Files.createDirectories(Path.of(args[1]));
        List<Map<String, Object>> bindings = new ArrayList<>();
        boolean passed = true;
        for (Object request : requests) {
            Map<String, Object> report = verify(object(request), directory, bindings.size() + 1);
            bindings.add(report);
            passed &= Boolean.TRUE.equals(report.get("passed"));
        }
        VerificationEvidence.write(directory.resolve("report.json"),
                Map.of("version", 1, "passed", passed, "bindings", bindings));
        if (!passed) System.exit(1);
    }

    private static Map<String, Object> verify(Map<String, Object> request, Path directory, int bindingIndex) {
        Map<String, Object> binding = new LinkedHashMap<>();
        for (String name : List.of("name", "machine", "subject", "binding")) binding.put(name, request.get(name));
        List<Map<String, Object>> verdicts = new ArrayList<>();
        binding.put("verdicts", verdicts);
        String engine = (String) request.get("engine");
        try {
            if (!List.of("finite", "symbolic", "both").contains(engine)) {
                throw new IllegalArgumentException("Unknown verification engine " + engine);
            }
            if (engine.equals("finite") && request.containsKey("method")) {
                throw new IllegalArgumentException("A scoped method requires the symbolic engine");
            }
            if (engine.equals("symbolic") && !object(request.get("restrictions")).isEmpty()) {
                throw new IllegalArgumentException("Input restrictions require the finite engine");
            }
            try (TransitionOracle oracle = oracle(request)) {
                binding.put("contract_id", oracle.contractId());
                ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
                if (request.containsKey("replayFile")) {
                    binding.put("stored_replay", replayStored(oracle, profile, request));
                }
                if (engine.equals("finite") || engine.equals("both")) {
                    verdicts.add(finite(oracle, profile, request, directory, bindingIndex));
                }
                if (engine.equals("symbolic") || engine.equals("both")) {
                    verdicts.add(symbolic(oracle, profile, request, directory, bindingIndex));
                }
            }
        } catch (IOException | ReflectiveOperationException | IllegalArgumentException | SaulVerificationException
                | LinkageError failure) {
            binding.put("detail", failure.toString());
        }
        boolean replayPassed = !binding.containsKey("stored_replay")
                || "confirmed".equals(object(binding.get("stored_replay")).get("status"));
        boolean passed = !binding.containsKey("detail") && !verdicts.isEmpty() && replayPassed
                && verdicts.stream().allMatch(verdict -> Boolean.TRUE.equals(verdict.get("passed")));
        binding.put("passed", passed);
        for (Map<String, Object> verdict : verdicts) {
            System.out.printf("%s %s %s %s%n", binding.get("name"), verdict.get("engine"), verdict.get("scope"),
                    verdict.get("status"));
        }
        if (binding.containsKey("detail")) System.out.println(binding.get("name") + " " + binding.get("detail"));
        return binding;
    }

    private static TransitionOracle oracle(Map<String, Object> request) throws IOException, ClassNotFoundException {
        Path laws = Path.of((String) request.get("laws"));
        Path proof = request.containsKey("proof") ? Path.of((String) request.get("proof")) : null;
        ClassLoader loader = VerificationCommand.class.getClassLoader();
        Class<?> subject = Class.forName((String) request.get("subject"), false, loader);
        Class<?> binding = Class.forName((String) request.get("binding"), false, loader);
        return new TransitionOracle(NativeLoader.load(), laws.toString(), Files.readAllBytes(laws),
                proof == null ? null : proof.toString(), proof == null ? null : Files.readAllBytes(proof),
                (String) request.get("machine"), subject, binding);
    }

    private static Map<String, Object> finite(TransitionOracle oracle, ExecutionProfile profile,
                                               Map<String, Object> request, Path directory, int bindingIndex) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("engine", "finite");
        report.put("scope", "class");
        report.put("assumptions", profile.assumptions());
        boolean bounded = Boolean.TRUE.equals(request.get("bounded"));
        report.put("bounded_requested", bounded);
        try {
            FiniteVerifier.Options options = finiteOptions(request);
            FiniteVerifier.Result result = FiniteVerifier.verify(oracle, profile, options);
            String outcome = code(result.status());
            boolean passed = result.status() == FiniteVerifier.Status.VERIFIED
                    || result.status() == FiniteVerifier.Status.BOUNDED && bounded;
            report.put("status", outcome);
            report.put("passed", passed);
            report.put("frontier_closed", result.frontierClosed());
            report.put("domains", result.domains());
            if (result.domains().values().stream().flatMap(parameters -> parameters.values().stream())
                    .anyMatch(parameter -> !Boolean.TRUE.equals(parameter.get("completeModelDomain")))) {
                report.put("scope", "bounded");
            }
            report.put("counts", Map.of("visited_states", result.visitedStates(), "initializations",
                    result.checkedInitializations(), "actions", result.checkedActions(), "work", result.workUsed()));
            report.put("limits", Map.of("states", result.maxStates(), "work", result.maxWork()));
            List<String> diagnostics = new ArrayList<>(result.diagnostics());
            if (result.status() == FiniteVerifier.Status.BOUNDED && !bounded) {
                diagnostics.add("Bounded closure requires bounded = true");
            }
            report.put("diagnostics", diagnostics);
            if (result.failure() != null) {
                report.put("verdict", result.failure().verdict());
                report.put("observation", result.failure().observation());
                saveEvidence(oracle, report, directory, "binding-" + bindingIndex + "-finite",
                        VerificationEvidence.reachable(oracle, result.domains(), result.trace()), result.domains());
            }
        } catch (IOException | IllegalArgumentException | SaulVerificationException failure) {
            engineFailure(report, failure);
        }
        return report;
    }

    private static FiniteVerifier.Options finiteOptions(Map<String, Object> request) {
        FiniteVerifier.Options options = FiniteVerifier.Options.defaults().limits(number(request, "maxStates").intValueExact(),
                number(request, "maxWork").longValueExact());
        for (Map.Entry<String, Object> entry : object(request.get("restrictions")).entrySet()) {
            String[] key = entry.getKey().split("\\.", -1);
            if (key.length != 2 || key[0].isBlank() || key[1].isBlank()) {
                throw new IllegalArgumentException("Expected a restriction key of the form operation.parameter: " + entry.getKey());
            }
            String action = "init".equals(key[0]) ? "" : key[0];
            String value = (String) entry.getValue();
            if ("true".equals(value) || "false".equals(value)) {
                options = options.restrictBoolean(action, key[1], Boolean.parseBoolean(value));
            } else {
                String[] range = value.split("\\.\\.", -1);
                if (range.length != 2) throw new IllegalArgumentException("Expected true, false or lower..upper for " + entry.getKey());
                options = options.restrictRange(action, key[1], new BigInteger(range[0].trim()), new BigInteger(range[1].trim()));
            }
        }
        return options;
    }

    private static Map<String, Object> symbolic(TransitionOracle oracle, ExecutionProfile profile,
                                                  Map<String, Object> request, Path directory, int bindingIndex) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("engine", "symbolic");
        report.put("scope", request.containsKey("method") ? "method" : "class");
        report.put("assumptions", profile.assumptions());
        try {
            SymbolicVerifier verifier = new SymbolicVerifier(oracle, (String) request.get("solver"),
                    number(request, "timeoutMillis").intValueExact());
            SymbolicVerifier.Result result = request.containsKey("method") ? verifier.method((String) request.get("method"))
                    : verifier.verifyClass();
            report.put("solver", request.get("solver"));
            report.put("timeout_millis", request.get("timeoutMillis"));
            report.put("solver_version", result.solverVersion());
            report.putAll(symbolicResult(oracle, profile, directory, bindingIndex, 0, result));
            return report;
        } catch (IllegalArgumentException | SaulVerificationException failure) {
            engineFailure(report, failure);
            return report;
        }
    }

    private static Map<String, Object> symbolicResult(TransitionOracle oracle, ExecutionProfile profile, Path directory,
                                                      int bindingIndex, int index, SymbolicVerifier.Result result) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("scope", code(result.scope()));
        report.put("status", code(result.status()));
        report.put("passed", result.verified());
        report.put("assumptions", result.assumptions());
        report.put("detail", result.detail());
        if (result.action() != null) report.put("action", result.action());
        Map<String, Object> domains = symbolicDomains(result.inputDomains());
        report.put("domains", domains);
        if (!result.obligations().isEmpty()) {
            List<Map<String, Object>> children = new ArrayList<>();
            for (SymbolicVerifier.Result child : result.obligations()) {
                children.add(symbolicResult(oracle, profile, directory, bindingIndex, children.size() + 1, child));
            }
            report.put("obligations", children);
        }
        if (result.difference() != null) report.put("difference", code(result.difference()));
        if (result.status() == SymbolicVerifier.Status.COUNTEREXAMPLE
                && result.scope() != SymbolicVerifier.Scope.CLASS) {
            report.put("inputs", result.inputs());
            try {
                boolean constructor = result.scope() == SymbolicVerifier.Scope.CONSTRUCTOR;
                Map<String, Object> evidence = constructor
                        ? VerificationEvidence.reachable(oracle, domains, Map.of("init_args", result.inputs(), "steps", List.of()))
                        : VerificationEvidence.assumed(oracle, result, VerificationEvidence.defaultConstruction(profile));
                evidence.put("engine", "symbolic");
                saveEvidence(oracle, report, directory, "binding-" + bindingIndex + "-symbolic-" + index, evidence,
                        constructor ? domains : VerificationEvidence.symbolicDomain(oracle, result.action()));
            } catch (IOException | IllegalArgumentException failure) {
                report.put("evidence_error", failure.toString());
            }
        }
        return report;
    }

    private static Map<String, Object> symbolicDomains(Map<String, InputDomain> inputs) {
        Map<String, Object> domains = new LinkedHashMap<>();
        for (Map.Entry<String, InputDomain> entry : inputs.entrySet()) {
            InputDomain input = entry.getValue();
            Object minimum = input.booleanDomain() ? false : input.minimum();
            Object maximum = input.booleanDomain() ? true : input.maximum();
            domains.put(entry.getKey(), Map.of("javaType", input.javaType().getTypeName(),
                    "representable", Map.of("minimum", minimum, "maximum", maximum),
                    "completeModelDomain", input.fullModelDomain()));
        }
        return domains;
    }

    private static void saveEvidence(TransitionOracle oracle, Map<String, Object> report, Path directory, String file,
                                     Map<String, Object> evidence, Map<String, ?> domains) throws IOException {
        String relative = "evidence/" + file + "-" + digest(evidence) + ".json";
        VerificationEvidence.write(directory.resolve(relative), evidence);
        report.put("evidence", relative);
        try {
            VerificationEvidence.Replay replay = VerificationEvidence.replay(evidence, oracle, domains);
            report.put("replay_status", code(replay.status));
            report.put("replay", Map.of("status", code(replay.status), "detail", replay.detail));
        } catch (IOException | SaulVerificationException failure) {
            report.put("replay_status", "unconfirmed");
            report.put("replay", Map.of("status", "unconfirmed", "detail", failure.toString()));
        }
    }

    private static Map<String, Object> replayStored(TransitionOracle oracle, ExecutionProfile profile,
                                                    Map<String, Object> request) {
        try {
            Path file = Path.of((String) request.get("replayFile"));
            Map<String, Object> saved = object(JsonCodec.parse(Files.readAllBytes(file)));
            final VerificationEvidence.Replay replay;
            if ("assumed_state".equals(saved.get("kind"))) {
                replay = VerificationEvidence.replaySymbolic(file, oracle);
            } else if ("symbolic".equals(saved.get("engine"))) {
                replay = VerificationEvidence.replay(saved, oracle, symbolicDomains(profile.constructorDomains()));
            } else {
                replay = VerificationEvidence.replay(file, oracle, finiteOptions(request));
            }
            return Map.of("status", code(replay.status), "detail", replay.detail, "file", file.toString());
        } catch (IOException | IllegalArgumentException | ClassCastException | SaulVerificationException failure) {
            return Map.of("status", "unconfirmed", "detail", failure.toString());
        }
    }

    private static String digest(Map<String, Object> evidence) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(JsonCodec.write(evidence));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(String.format("%02x", value & 0xFF));
            return result.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void engineFailure(Map<String, Object> report, Throwable failure) {
        report.putIfAbsent("status", "unsupported");
        report.put("passed", false);
        report.put("detail", failure.toString());
    }

    private static BigInteger number(Map<String, Object> request, String name) {
        return InputDomain.exactInteger(request.get(name));
    }

    private static String code(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }
}
