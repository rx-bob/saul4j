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
import java.util.Objects;
import java.util.function.Predicate;

/** Runs an annotated Saul contract from an ordinary Java test. */
public final class SaulVerifier {
    private SaulVerifier() {}

    /** Verifies the contract using the annotated fixture and its subject binding. */
    public static void verify(Object fixture) {
        Objects.requireNonNull(fixture, "fixture");
        run(fixture.getClass(), fixture, null);
    }

    /** Verifies a contract with a class-based subject binding. */
    public static void verify(Class<?> fixtureType) {
        run(Objects.requireNonNull(fixtureType, "fixtureType"), null, null);
    }

    /** Finds and minimizes a conformance failure whose identity matches the predicate. */
    public static SaulViolation assertViolation(Object fixture, Predicate<SaulViolation.Identity> expected) {
        Objects.requireNonNull(fixture, "fixture");
        return run(fixture.getClass(), fixture, Objects.requireNonNull(expected, "expected"));
    }

    /** Finds and minimizes a matching violation for a class-based subject binding. */
    public static SaulViolation assertViolation(Class<?> fixtureType, Predicate<SaulViolation.Identity> expected) {
        return run(Objects.requireNonNull(fixtureType, "fixtureType"), null,
                Objects.requireNonNull(expected, "expected"));
    }

    private static SaulViolation run(Class<?> fixture, Object instance, Predicate<SaulViolation.Identity> expected) {
        SaulContract contract = fixture.getAnnotation(SaulContract.class);
        if (contract == null) {
            throw new SaulVerificationException("Missing @SaulContract on " + fixture.getName());
        }
        if (contract.laws().isEmpty() || contract.machine().isEmpty()) {
            throw new SaulVerificationException("@SaulContract requires a laws source and machine name");
        }
        byte[] laws = load(fixture, contract.laws());
        String proofName = contract.proof().isEmpty() ? null : contract.proof();
        byte[] proof = proofName == null ? null : load(fixture, proofName);
        ReplayBinding adapter;
        if (instance instanceof SaulTypedMachine<?>) {
            SaulTypedMachine<?> typed = (SaulTypedMachine<?>) instance;
            if (!contract.machine().equals(typed.machineName())) {
                throw new SaulVerificationException("Generated adapter for " + typed.machineName()
                        + " cannot verify machine " + contract.machine());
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
        ConformanceRunner runner = new ConformanceRunner(NativeLoader.load(), adapter);
        if (expected != null) {
            return runner.assertViolation(contract.laws(), laws, proofName, proof, contract.machine(),
                    contract.seed(), contract.traces(), contract.maxSteps(), expected);
        }
        runner.verify(contract.laws(), laws, proofName, proof, contract.machine(), contract.seed(),
                contract.traces(), contract.maxSteps());
        return null;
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

    private static byte[] load(Class<?> fixture, String name) {
        String absoluteResource = name.startsWith("/") ? name : "/" + name;
        try (InputStream resource = fixture.getResourceAsStream(absoluteResource)) {
            return resource == null ? Files.readAllBytes(Path.of(name)) : resource.readAllBytes();
        } catch (IOException failure) {
            SaulVerificationException error = new SaulVerificationException("Cannot load Saul source " + name);
            error.initCause(failure);
            throw error;
        }
    }
}
