package dev.saul4j.junit;

import dev.saul4j.SaulContract;
import dev.saul4j.SaulVerifier;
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
            SaulVerifier.verify(context.getRequiredTestInstance());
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
}
