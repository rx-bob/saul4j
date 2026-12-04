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
        Binding binding = bind(fixture, instance);
        SaulContract contract = binding.contract;
        return binding.runner.verifyWithCoverage(binding.lawsName, binding.laws, binding.proofName, binding.proof,
                binding.machine, contract == null ? 42L : contract.seed(), contract == null ? 100 : contract.traces(), contract == null ? 25 : contract.maxSteps(),
                contract == null ? List.of() : List.of(contract.requiredCoverage()), options);
    }

    private static SaulViolation assertViolation(Class<?> fixture, Object instance, Predicate<SaulViolation.Identity> expected,
                                                 SaulWitnessOptions saved) {
        Objects.requireNonNull(expected, "expected");
        Binding binding = bind(fixture, instance);
        SaulContract contract = binding.contract;
        return binding.runner.assertViolation(binding.lawsName, binding.laws, binding.proofName, binding.proof,
                binding.machine, contract == null ? 42L : contract.seed(), contract == null ? 100 : contract.traces(), contract == null ? 25 : contract.maxSteps(), expected, saved);
    }

    private static Binding bind(Class<?> fixture, Object instance) {
        SaulContract contract = fixture.getAnnotation(SaulContract.class);
        SaulContractDescriptor descriptor = contract == null && instance instanceof SaulTypedMachine<?>
                ? ((SaulTypedMachine<?>) instance).contractDescriptor() : null;
        if (contract == null && descriptor == null) {
            throw new SaulVerificationException("Missing @SaulContract on " + fixture.getName());
        }
        String lawsName = contract == null ? descriptor.getLaws() : contract.laws();
        String machine = contract == null ? descriptor.getMachine() : contract.machine();
        String proofName = contract == null ? descriptor.getProof()
                : contract.proof().isEmpty() ? null : contract.proof();
        if (lawsName.isEmpty() || machine.isEmpty()) {
            throw new SaulVerificationException("@SaulContract requires a laws source and machine name");
        }
        byte[] laws = load(fixture, lawsName, contract != null);
        byte[] proof = proofName == null ? null : load(fixture, proofName, contract != null);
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
        return new Binding(contract, machine, lawsName, laws, proofName, proof, new ConformanceRunner(NativeLoader.load(), adapter));
    }

    private static final class Binding {
        final SaulContract contract;
        final String machine;
        final String lawsName;
        final byte[] laws;
        final String proofName;
        final byte[] proof;
        final ConformanceRunner runner;

        Binding(SaulContract contract, String machine, String lawsName, byte[] laws, String proofName, byte[] proof, ConformanceRunner runner) {
            this.contract = contract;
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
