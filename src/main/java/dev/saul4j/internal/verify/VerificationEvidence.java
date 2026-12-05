package dev.saul4j.internal.verify;

import dev.saul4j.SaulContract;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.MachineAdapter.StepResult;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Portable evidence for JUnit or a consumer task. Assumed states are restored only on an isolated fresh fixture. */
public final class VerificationEvidence {
    public enum Status { CONFIRMED, UNCONFIRMED, INCONSISTENT }

    public static final class Replay {
        public final Status status;
        public final String detail;
        public final Map<String, Object> expected, actual;
        Replay(Status status, String detail, Map<String, Object> expected, Map<String, Object> actual) {
            this.status = status;
            this.detail = detail;
            this.expected = expected;
            this.actual = actual;
        }
    }

    private VerificationEvidence() {}

    public static Map<String, Object> reachable(TransitionOracle oracle, Map<String, ?> domain,
                                                 Map<String, Object> trace) throws IOException {
        Map<String, Object> evidence = envelope(oracle, domain, "reachable_trace");
        evidence.put("trace", trace);
        return evidence;
    }

    public static Map<String, Object> assumed(TransitionOracle oracle, Map<String, ?> domain,
            Map<String, ?> fields, String action, List<?> inputs, List<?> construction) throws IOException {
        Map<String, Object> evidence = envelope(oracle, domain, "assumed_state");
        Map<String, Object> typed = new LinkedHashMap<>();
        ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
        for (Field field : profile.concreteFields()) {
            String id = ExecutionProfile.fieldId(field);
            if (!fields.containsKey(id)) throw new IllegalArgumentException("missing solver field " + id);
            typed.put(id, Map.of("type", field.getType().getName(), "value", fields.get(id)));
        }
        if (fields.size() != typed.size()) throw new IllegalArgumentException("unknown solver field");
        evidence.put("pre_state", typed);
        evidence.put("action", Map.of("name", action, "args", inputs));
        evidence.put("construction", construction);
        return evidence;
    }

    public static Map<String, Object> assumed(TransitionOracle oracle, SymbolicVerifier.Result result,
                                                List<?> construction) throws IOException {
        if (result.status() != SymbolicVerifier.Status.COUNTEREXAMPLE
                || result.scope() != SymbolicVerifier.Scope.METHOD) {
            throw new IllegalArgumentException("Expected a symbolic method counterexample");
        }
        Map<String, Object> evidence = assumed(oracle, symbolicDomain(oracle, result.action()),
                result.preState(), result.action(), result.inputs(), construction);
        if (!result.predictedModel().isEmpty()) evidence.put("predicted_model", result.predictedModel());
        if (!result.predictedJava().isEmpty()) evidence.put("predicted_java", result.predictedJava());
        return evidence;
    }

    /** Computes the live domain identity for an assumed-state action. */
    public static Map<String, Object> symbolicDomain(TransitionOracle oracle, String action) {
        ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
        Map<String, InputDomain> inputs = profile.actionDomains(action);
        if (inputs == null) throw new IllegalArgumentException("Unknown symbolic action " + action);
        return Map.of("action", action, "inputs", describe(inputs), "constructor", describe(profile.constructorDomains()));
    }

    private static Map<String, Object> describe(Map<String, InputDomain> domains) {
        Map<String, Object> result = new LinkedHashMap<>();
        domains.forEach((name, input) -> result.put(name, input.booleanDomain() ? Map.of("type", "boolean")
                : Map.of("type", input.javaType().getName(), "minimum", input.minimum(), "maximum", input.maximum(),
                        "completeModelDomain", input.fullModelDomain())));
        return result;
    }

    public static List<Object> defaultConstruction(ExecutionProfile profile) {
        List<Object> inputs = new ArrayList<>();
        for (InputDomain input : profile.constructorDomains().values()) {
            inputs.add(input.booleanDomain() ? false : BigInteger.ZERO.max(input.minimum()).min(input.maximum()));
        }
        return inputs;
    }

    private static Map<String, Object> envelope(TransitionOracle oracle, Map<String, ?> domain, String kind) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", 1);
        result.put("kind", kind);
        result.put("machine", oracle.machine());
        result.put("contract_id", oracle.contractId());
        result.put("bytecode", bytecode(oracle.subject(), ExecutionProfile.inspect(oracle.subject(), oracle.description())));
        result.put("domain", domain);
        return result;
    }

    private static Map<String, Object> bytecode(VerificationSubject subject, ExecutionProfile profile) throws IOException {
        Map<String, Object> ids = new TreeMap<>();
        Map<String, Class<?>> classes = new LinkedHashMap<>();
        List<Class<?>> roots = new ArrayList<>(List.of(subject.subjectType(), subject.bindingType()));
        roots.addAll(profile.inspectedClasses());
        SaulContract contract = subject.bindingType().getAnnotation(SaulContract.class);
        if (contract != null) {
            roots.addAll(Arrays.asList(contract.rejectedExceptions()));
            for (SaulContract.Rejection rejection : contract.rejections()) roots.add(rejection.exception());
        }
        for (Class<?> root : roots) {
            for (Class<?> c = root; c != null && c.getClassLoader() != null; c = c.getSuperclass()) {
                Class<?> previous = classes.putIfAbsent(c.getName(), c);
                if (previous != null) {
                    if (previous != c) throw new IOException("ambiguous compiled class identity: " + c.getName());
                    continue;
                }
                try (InputStream bytes = c.getResourceAsStream("/" + c.getName().replace('.', '/') + ".class")) {
                    if (bytes == null) throw new IOException("compiled class unavailable: " + c.getName());
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes());
                    StringBuilder hex = new StringBuilder();
                    for (byte b : digest) hex.append(String.format("%02x", b));
                    ids.put(c.getName(), hex.toString());
                } catch (NoSuchAlgorithmException failure) {
                    throw new AssertionError(failure);
                }
            }
        }
        return Map.of("subject", subject.subjectType().getName(), "binding", subject.bindingType().getName(), "sha256", ids);
    }

    public static void write(Path path, Map<String, Object> evidence) throws IOException {
        Path directory = Files.createDirectories(path.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(directory, ".evidence-", ".tmp");
        try {
            Files.write(temporary, JsonCodec.write(evidence));
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Replays a finite witness against the current binding, contract and configured restrictions. */
    public static Replay replay(Path path, TransitionOracle oracle, FiniteVerifier.Options options) throws IOException {
        ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
        return replay(path, oracle, FiniteVerifier.domains(oracle, profile, options));
    }

    /** Reconstructs an assumed state against the current binding, contract and legal method domain. */
    public static Replay replaySymbolic(Path path, TransitionOracle oracle) throws IOException {
        Map<String, Object> evidence = object(JsonCodec.parse(Files.readAllBytes(path)));
        try {
            if (!"assumed_state".equals(evidence.get("kind"))) return unconfirmed("expected assumed-state evidence");
            String action = (String) object(evidence.get("action")).get("name");
            return replay(evidence, oracle, symbolicDomain(oracle, action));
        } catch (IllegalArgumentException | ClassCastException | NullPointerException failure) {
            return unconfirmed(failure.toString());
        }
    }

    public static Replay replay(Path path, TransitionOracle oracle, Map<String, ?> domain) throws IOException {
        return replay(object(JsonCodec.parse(Files.readAllBytes(path))), oracle, domain);
    }

    public static Replay replay(Map<String, Object> evidence, TransitionOracle oracle, Map<String, ?> domain) throws IOException {
        ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
        try {
            if (!"1".equals(String.valueOf(evidence.get("version"))) || !oracle.machine().equals(evidence.get("machine"))
                    || !oracle.contractId().equals(evidence.get("contract_id"))
                    || !bytecode(oracle.subject(), profile).equals(evidence.get("bytecode"))
                    || !canonical(domain).equals(canonical(evidence.get("domain")))) {
                return unconfirmed("incompatible evidence version, model, bytecode, or domain");
            }
            if ("reachable_trace".equals(evidence.get("kind"))) {
                if (!profile.classEligible()) return unconfirmed(profile.classProblems().toString());
                Map<String, Object> trace = object(evidence.get("trace"));
                List<?> steps = list(trace.get("steps"));
                try (TransitionOracle.Replay replay = oracle.newReplay()) {
                    TransitionOracle.Result result = replay.initialize(checked(profile.constructorDomains(), trace.get("init_args"), domain.get("")));
                    for (Object step : steps) {
                        if (!result.matched() || replay.subject() == null) return unconfirmed("trace prefix no longer matches");
                        Map<String, Object> action = object(object(step).get("action"));
                        String name = (String) action.get("name");
                        result = replay.step(name, checked(profile.actionDomains(name), action.get("args"), domain.get(name)));
                    }
                    return new Replay(result.matched() ? Status.INCONSISTENT : Status.CONFIRMED,
                            result.matched() ? "reachable trace matched" : "reachable divergence",
                            result.verdict(), result.observation());
                }
            }
            if (!"assumed_state".equals(evidence.get("kind"))) return unconfirmed("unknown evidence kind");
            return restore(evidence, oracle, profile);
        } catch (ReflectiveOperationException | IllegalArgumentException | ArithmeticException | ClassCastException | NullPointerException failure) {
            return unconfirmed(failure.toString());
        }
    }

    private static Replay restore(Map<String, Object> evidence, TransitionOracle oracle, ExecutionProfile profile)
            throws ReflectiveOperationException {
        VerificationSubject binding = oracle.subject();
        Map<String, Object> action = object(evidence.get("action"));
        String name = (String) action.get("name");
        List<?> args = checked(profile.actionDomains(name), action.get("args"));
        if (!profile.constructorProblems().isEmpty() || !profile.actionProblems(name).isEmpty()) {
            return unconfirmed("constructor or method outside execution profile");
        }
        // Every instance field must be represented before this isolated fixture can stand in for the solver assignment.
        for (Class<?> type = binding.subjectType(); type != Object.class; type = type.getSuperclass()) {
            for (Field f : type.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !profile.concreteFields().contains(f)) {
                    return unconfirmed("cannot reconstruct instance field " + f);
                }
            }
        }
        Object instance;
        List<?> init = checked(profile.constructorDomains(), evidence.get("construction"));
        try (TransitionOracle.Replay replay = oracle.newReplay()) {
            TransitionOracle.Result start = replay.initialize(init);
            if (!start.matched() || !start.accepted()) return unconfirmed("construction did not produce a matching subject");
            instance = replay.subject();
        }
        Map<String, Object> recorded = object(evidence.get("pre_state"));
        if (recorded.size() != profile.concreteFields().size()) return unconfirmed("incomplete pre-state");
        Map<Field, Object> desired = new LinkedHashMap<>();
        for (Field f : profile.concreteFields()) {
            Map<String, Object> entry = object(recorded.get(ExecutionProfile.fieldId(f)));
            if (!f.getType().getName().equals(entry.get("type"))) return unconfirmed("wrong field type for " + f);
            Object value = primitive(f.getType(), entry.get("value"));
            if (!f.trySetAccessible()) return unconfirmed("inaccessible " + f);
            if (!value.equals(f.get(instance))) {
                if (Modifier.isFinal(f.getModifiers())) return unconfirmed("cannot restore final field " + f);
                f.set(instance, value);
            }
            desired.put(f, value);
        }
        for (Map.Entry<Field, Object> entry : desired.entrySet()) {
            if (!entry.getValue().equals(entry.getKey().get(instance))) return unconfirmed("installed pre-state differs");
        }
        Map<String, Object> pre = binding.state(instance, binding.projectedFields().keySet());
        Map<String, Object> expected = oracle.modelStep(pre, name, args);
        Map<String, Object> actual;
        try {
            StepResult result = binding.step(instance, name, args);
            actual = object(JsonCodec.parse(binding.observation(result, instance, pre.keySet())));
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError) throw (VirtualMachineError) failure;
            if (failure instanceof ThreadDeath) throw (ThreadDeath) failure;
            actual = Map.of("status", "host_crash");
        }
        boolean differs = !canonical(expected).equals(canonical(actual));
        if (evidence.containsKey("predicted_model") && !canonical(expected).equals(canonical(evidence.get("predicted_model")))
                || evidence.containsKey("predicted_java") && !canonical(actual).equals(canonical(evidence.get("predicted_java")))) {
            return new Replay(Status.INCONSISTENT, "symbolic and concrete outcomes differ", expected, actual);
        }
        return new Replay(differs ? Status.CONFIRMED : Status.INCONSISTENT,
                differs ? "divergence from an assumed pre-state" : "concrete outcomes match", expected, actual);
    }

    private static Object primitive(Class<?> type, Object value) {
        if (type == boolean.class && value instanceof Boolean) return value;
        BigInteger n = InputDomain.exactInteger(value);
        if (type == byte.class) return n.byteValueExact();
        if (type == short.class) return n.shortValueExact();
        if (type == int.class) return n.intValueExact();
        if (type == long.class) return n.longValueExact();
        if (type == char.class && n.signum() >= 0 && n.bitLength() <= 16) return (char) n.intValue();
        throw new IllegalArgumentException("invalid primitive assignment " + value + " for " + type);
    }

    private static List<?> checked(Map<String, InputDomain> domains, Object tuple) {
        return checked(domains, tuple, null);
    }

    private static List<?> checked(Map<String, InputDomain> domains, Object tuple, Object restrictions) {
        List<?> inputs = list(tuple);
        if (domains == null || domains.size() != inputs.size()) throw new IllegalArgumentException("invalid evidence operation or arity");
        Map<String, Object> selected = restrictions == null ? Map.of() : object(restrictions);
        int i = 0;
        for (var entry : domains.entrySet()) {
            InputDomain domain = entry.getValue();
            Object value = inputs.get(i++);
            if (!domain.contains(value)) throw new IllegalArgumentException("evidence input outside " + domain);
            Object report = selected.get(entry.getKey());
            if (report != null) {
                Map<String, Object> bounds = object(object(report).get("enumerated"));
                Object lower = bounds.get("minimum");
                Object upper = bounds.get("maximum");
                if (domain.booleanDomain() ? (!value.equals(lower) && !value.equals(upper))
                        : InputDomain.exactInteger(value).compareTo(InputDomain.exactInteger(lower)) < 0
                        || InputDomain.exactInteger(value).compareTo(InputDomain.exactInteger(upper)) > 0) {
                    throw new IllegalArgumentException("evidence input outside restricted domain for " + entry.getKey());
                }
            }
        }
        return inputs;
    }

    private static Replay unconfirmed(String detail) { return new Replay(Status.UNCONFIRMED, detail, Map.of(), Map.of()); }
    private static Object canonical(Object data) { return JsonCodec.parse(JsonCodec.write(data)); }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object v) {
        if (!(v instanceof Map)) throw new IllegalArgumentException("expected evidence object");
        return (Map<String, Object>) v;
    }
    private static List<?> list(Object v) {
        if (!(v instanceof List)) throw new IllegalArgumentException("expected evidence array");
        return (List<?>) v;
    }
}
