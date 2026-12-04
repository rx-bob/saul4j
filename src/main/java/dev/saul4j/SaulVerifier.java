package dev.saul4j;

import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.ReplayBinding;
import dev.saul4j.internal.TypedMachineBinding;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/** Runs an annotated Saul contract from an ordinary Java test. */
public final class SaulVerifier {
    private SaulVerifier() {}

    /** Verifies the contract using the annotated fixture and its subject binding. */
    public static void verify(Object fixture) {
        verifyWithCoverage(fixture);
    }

    /** Verifies a contract with a class-based subject binding. */
    public static void verify(Class<?> fixtureType) {
        verifyWithCoverage(fixtureType);
    }

    /** Verifies an annotated fixture and returns its observed coverage. */
    public static SaulCoverageReport verifyWithCoverage(Object fixture) {
        Objects.requireNonNull(fixture, "fixture");
        return verifyWithCoverage(fixture.getClass(), fixture, null);
    }

    /** Verifies a class-based binding and returns its observed coverage. */
    public static SaulCoverageReport verifyWithCoverage(Class<?> fixtureType) {
        return verifyWithCoverage(Objects.requireNonNull(fixtureType, "fixtureType"), null, null);
    }

    /** Verifies using witnesses from the selected file and bounded guided search. */
    public static SaulCoverageReport verifyWithCoverage(Object fixture, SaulWitnessOptions options) {
        Objects.requireNonNull(fixture, "fixture");
        return verifyWithCoverage(fixture.getClass(), fixture, Objects.requireNonNull(options, "options"));
    }

    /** Verifies a class-based binding using saved and bounded-search witnesses. */
    public static SaulCoverageReport verifyWithCoverage(Class<?> fixtureType, SaulWitnessOptions options) {
        return verifyWithCoverage(Objects.requireNonNull(fixtureType, "fixtureType"), null,
                Objects.requireNonNull(options, "options"));
    }

    /** Finds and minimizes a conformance failure whose identity matches the predicate. */
    public static SaulViolation assertViolation(Object fixture, Predicate<SaulViolation.Identity> expected) {
        Objects.requireNonNull(fixture, "fixture");
        return assertViolation(fixture.getClass(), fixture, expected, null);
    }

    /** Replays saved inputs first, then searches the seeded run for a matching violation. */
    public static SaulViolation assertViolation(Object fixture, Predicate<SaulViolation.Identity> expected,
                                                SaulWitnessOptions saved) {
        Objects.requireNonNull(fixture, "fixture");
        return assertViolation(fixture.getClass(), fixture, expected, Objects.requireNonNull(saved, "saved"));
    }

    /** Finds and minimizes a matching violation for a class-based subject binding. */
    public static SaulViolation assertViolation(Class<?> fixtureType, Predicate<SaulViolation.Identity> expected) {
        return assertViolation(Objects.requireNonNull(fixtureType, "fixtureType"), null, expected, null);
    }

    private static SaulCoverageReport verifyWithCoverage(Class<?> fixture, Object instance, SaulWitnessOptions options) {
        return new Run(fixture, instance).withWitness(options).verifyWithCoverage();
    }

    private static SaulViolation assertViolation(Class<?> fixture, Object instance, Predicate<SaulViolation.Identity> expected,
                                                 SaulWitnessOptions saved) {
        return new Run(fixture, instance).withWitness(saved).assertViolation(expected);
    }

    /**
     * Starts with the generated contract defaults and the fixture annotation. Settings on the returned
     * run override the annotation. Each call creates an independent configuration for the same fixture.
     */
    public static Run forMachine(Object fixture) {
        Objects.requireNonNull(fixture, "fixture");
        return new Run(fixture.getClass(), fixture);
    }

    public static final class Run {
        private final Class<?> fixture;
        private final Object instance;
        private long seed;
        private int traces;
        private int maxSteps;
        private List<String> required;
        private SaulWitnessOptions witnesses;

        private Run(Class<?> fixture, Object instance) {
            this.fixture = fixture;
            this.instance = instance;
            SaulContract annotation = fixture.getAnnotation(SaulContract.class);
            seed = annotation == null ? 42L : annotation.seed();
            traces = budget("traces", annotation == null ? 100 : annotation.traces());
            maxSteps = budget("maxSteps", annotation == null ? 25 : annotation.maxSteps());
            required = annotation == null ? List.of() : List.of(annotation.requiredCoverage());
        }

        public Run seed(long value) { seed = value; return this; }
        /** Zero disables seeded traces. */
        public Run traces(int value) { traces = budget("traces", value); return this; }
        public Run maxSteps(int value) { maxSteps = budget("maxSteps", value); return this; }
        /** Replaces annotated requirements. Call with no names to clear them. */
        public Run requiredCoverage(String... names) { required = List.of(names); return this; }
        public Run withWitness(SaulWitnessOptions options) { witnesses = options; return this; }

        /** Restricts this run to matching entries from the selected witness file. */
        public Run replayOnly(Path path) { witnesses = SaulWitnessOptions.replayOnly(path); return this; }

        public void verify() { verifyWithCoverage(); }

        public SaulCoverageReport verifyWithCoverage() {
            Binding binding = bind(fixture, instance);
            return binding.runner.verifyWithCoverage(binding.lawsName, binding.laws, binding.proofName, binding.proof,
                    binding.machine, seed, traces, maxSteps, required, witnesses);
        }

        public SaulViolation assertViolation(Predicate<SaulViolation.Identity> expected) {
            Binding binding = bind(fixture, instance);
            return binding.runner.assertViolation(binding.lawsName, binding.laws, binding.proofName, binding.proof,
                    binding.machine, seed, traces, maxSteps, Objects.requireNonNull(expected), required, witnesses);
        }

        private static int budget(String name, int value) {
            if (value < 0) throw new IllegalArgumentException(name + " must be nonnegative");
            return value;
        }
    }

    private static Binding bind(Class<?> fixture, Object instance) {
        SaulContract contract = fixture.getAnnotation(SaulContract.class);
        SaulContractDescriptor descriptor = instance instanceof SaulTypedMachine<?>
                ? ((SaulTypedMachine<?>) instance).contractDescriptor() : null;
        if (contract == null && descriptor == null) {
            throw new SaulVerificationException("Missing @SaulContract on " + fixture.getName());
        }
        boolean annotatedLaws = contract != null && !contract.laws().isEmpty();
        boolean annotatedProof = contract != null && !contract.proof().isEmpty();
        String lawsName = annotatedLaws ? contract.laws() : descriptor == null ? "" : descriptor.getLaws();
        String machine = contract != null && !contract.machine().isEmpty() ? contract.machine()
                : descriptor == null ? "" : descriptor.getMachine();
        String proofName = annotatedProof ? contract.proof()
                : annotatedLaws || descriptor == null ? null : descriptor.getProof();
        if (lawsName.isEmpty() || machine.isEmpty()) {
            throw new SaulVerificationException("@SaulContract requires a laws source and machine name");
        }
        byte[] laws = load(fixture, lawsName, annotatedLaws);
        byte[] proof = proofName == null ? null : load(fixture, proofName, annotatedProof);
        ReplayBinding adapter;
        if (instance instanceof SaulTypedMachine<?>) {
            SaulTypedMachine<?> typed = (SaulTypedMachine<?>) instance;
            if (!machine.equals(typed.machineName())) {
                throw new SaulVerificationException("Generated adapter for " + typed.machineName()
                        + " cannot verify machine " + machine);
            }
            adapter = new TypedMachineBinding(typed);
        } else if (hasFactory(fixture)) {
            if (instance == null) {
                throw new SaulVerificationException("A @SaulSubject factory requires a fixture instance");
            }
            adapter = new MachineAdapter(instance);
        } else {
            adapter = new MachineAdapter(subjectClass(fixture), fixture, contract.rejectedExceptions());
        }
        return new Binding(machine, lawsName, laws, proofName, proof, new ConformanceRunner(NativeLoader.load(), adapter));
    }

    private static final class Binding {
        final String machine;
        final String lawsName;
        final byte[] laws;
        final String proofName;
        final byte[] proof;
        final ConformanceRunner runner;

        Binding(String machine, String lawsName, byte[] laws, String proofName, byte[] proof, ConformanceRunner runner) {
            this.machine = machine;
            this.lawsName = lawsName;
            this.laws = laws;
            this.proofName = proofName;
            this.proof = proof;
            this.runner = runner;
        }
    }

    private static boolean hasFactory(Class<?> type) {
        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            for (Method method : cursor.getDeclaredMethods()) {
                if (method.isAnnotationPresent(SaulSubject.class)) return true;
            }
        }
        return false;
    }

    private static Class<?> subjectClass(Class<?> fixture) {
        if (fixture.isAnnotationPresent(SaulSubject.class)) return fixture;
        Class<?> subject = null;
        for (Class<?> member : fixture.getDeclaredClasses()) {
            if (member.isAnnotationPresent(SaulSubject.class)) {
                if (subject != null) throw new SaulVerificationException("Multiple @SaulSubject classes in " + fixture.getName());
                subject = member;
            }
        }
        if (subject == null) throw new SaulVerificationException("Missing @SaulSubject factory or class in " + fixture.getName());
        return subject;
    }

    private static byte[] load(Class<?> fixture, String name, boolean allowFile) {
        String absoluteResource = name.startsWith("/") ? name : "/" + name;
        try (InputStream resource = fixture.getResourceAsStream(absoluteResource)) {
            if (resource == null && !allowFile) throw new IOException("Missing classpath resource " + name);
            return resource == null ? Files.readAllBytes(Path.of(name)) : resource.readAllBytes();
        } catch (IOException failure) {
            SaulVerificationException error = new SaulVerificationException("Cannot load Saul source " + name);
            error.initCause(failure);
            throw error;
        }
    }
}
