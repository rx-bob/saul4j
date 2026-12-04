package dev.saul4j.junit;

import dev.saul4j.SaulContract;
import dev.saul4j.SaulSubject;
import dev.saul4j.SaulVerificationException;
import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestTemplateInvocationContext;
import org.junit.jupiter.api.extension.TestTemplateInvocationContextProvider;

public final class SaulExtension implements BeforeEachCallback, TestTemplateInvocationContextProvider {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SaulExtension.class);

    @Override public void beforeEach(ExtensionContext context) {
        Class<?> fixture = context.getRequiredTestClass();
        SaulContract contract = fixture.getAnnotation(SaulContract.class);
        if (contract == null) return;
        context.getRoot().getStore(NAMESPACE).getOrComputeIfAbsent(fixture, key -> {
            verify(fixture, context.getRequiredTestInstance(), contract);
            return Boolean.TRUE;
        });
    }

    @Override public boolean supportsTestTemplate(ExtensionContext context) {
        return context.getRequiredTestClass().isAnnotationPresent(SaulContract.class)
                && context.getRequiredTestMethod().isAnnotationPresent(TestTemplate.class);
    }

    @Override public Stream<TestTemplateInvocationContext> provideTestTemplateInvocationContexts(ExtensionContext context) {
        return Stream.of(new TestTemplateInvocationContext() {
            @Override public String getDisplayName(int invocationIndex) {
                return "Saul contract";
            }
        });
    }

    private static void verify(Class<?> fixture, Object instance, SaulContract contract) {
        if (contract.laws().isEmpty() || contract.machine().isEmpty()) {
            throw new SaulVerificationException("@SaulContract requires a laws source and machine name");
        }
        byte[] laws = load(fixture, contract.laws());
        String proofName = contract.proof().isEmpty() ? null : contract.proof();
        byte[] proof = proofName == null ? null : load(fixture, proofName);
        MachineAdapter adapter = hasFactory(fixture)
                ? new MachineAdapter(instance)
                : new MachineAdapter(subjectClass(fixture), contract.rejectedExceptions());
        new ConformanceRunner(NativeLoader.load(), adapter).verify(contract.laws(), laws, proofName, proof,
                contract.machine(), contract.seed(), contract.traces(), contract.maxSteps());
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
