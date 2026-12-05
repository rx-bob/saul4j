package dev.saul4j;

import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.verify.ExecutionProfile;
import dev.saul4j.internal.verify.FiniteVerifier;
import dev.saul4j.internal.verify.TransitionOracle;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FiniteVerifierTest {
    private static final String RETRY = """
            machine Retry
              field ready: Bool
              init(allow: Bool)
              action retry()
            end

            implement Retry
              def init(allow: Bool): StepResult(Retry)
                guard allow, :closed
                StepResult.accepted(Retry.new(ready: true))
              end

              on retry() do
                reject :denied
              end
            end
            """;

    @Test
    void closesCyclesAndIncludesRejectedInitialization() {
        var result = verify(StableRetry.class);
        assertEquals(FiniteVerifier.Status.VERIFIED, result.status(), () -> result.diagnostics().toString());
        assertTrue(result.frontierClosed());
        assertEquals(2, result.checkedInitializations());
        assertEquals(3, result.visitedStates());
        assertEquals(3, result.checkedActions());
    }

    @Test
    void keepsHiddenStateAcrossRejectedEdgesAndReturnsShortestFailure() {
        var result = verify(BrokenRetry.class);
        assertEquals(FiniteVerifier.Status.MISMATCH, result.status(), () -> result.diagnostics().toString());
        assertEquals(2, result.checkedInitializations());
        assertEquals(3, result.visitedStates());
        assertEquals(3, result.checkedActions());
        assertEquals(Map.of("init_args", List.of(true), "steps", List.of(retryStep(), retryStep(), retryStep())),
                result.trace());
        assertEquals("field_mismatch", result.failure().verdict().get("kind"));
    }

    @Test
    void findsFaultInSecondConstructorTupleBeforeExploringEdges() {
        var result = verify(BrokenConstructor.class);
        assertEquals(FiniteVerifier.Status.MISMATCH, result.status(), () -> result.diagnostics().toString());
        assertEquals(2, result.checkedInitializations());
        assertEquals(0, result.checkedActions());
        assertEquals(Map.of("init_args", List.of(true), "steps", List.of()), result.trace());
    }

    @Test
    void refusesProfileFromAnotherOracle() {
        try (TransitionOracle correct = retry(StableRetry.class); TransitionOracle faulty = retry(BrokenRetry.class)) {
            var profile = ExecutionProfile.inspect(correct.subject(), correct.description());
            var failure = assertThrows(IllegalArgumentException.class, () -> FiniteVerifier.verify(faulty, profile));
            assertTrue(failure.getMessage().contains("different verification subject"), failure.getMessage());
        }
    }

    private static TransitionOracle retry(Class<?> subject) {
        return new TransitionOracle(NativeLoader.load(), "Retry.saul", RETRY.getBytes(StandardCharsets.UTF_8),
                null, null, "Retry", subject, Mapping.class);
    }

    private static Map<String, Object> retryStep() {
        return Map.of("action", Map.of("name", "retry", "args", List.of()));
    }

    private static FiniteVerifier.Result verify(Class<?> subject) {
        try (TransitionOracle oracle = retry(subject)) {
            return FiniteVerifier.verify(oracle, ExecutionProfile.inspect(oracle.subject(), oracle.description()));
        }
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(exception = Closed.class, reason = "closed"),
            @SaulContract.Rejection(action = "retry", source = SaulContract.RejectionSource.FALSE_RETURN,
                    reason = "denied")
    })
    static final class Mapping {}

    static final class StableRetry {
        private boolean ready;
        private long attempts;

        @SaulInit StableRetry(boolean allow) {
            if (!allow) throw new Closed();
            ready = true;
        }

        @SaulAction(rejectOnFalse = true)
        public boolean retry() {
            if (attempts == 0) attempts = 0x100000001L;
            else if (attempts == 0x100000001L) attempts = 2;
            else attempts = 0;
            return false;
        }
    }

    static final class BrokenRetry {
        private boolean ready;
        private long attempts;

        @SaulInit BrokenRetry(boolean allow) {
            if (!allow) throw new Closed();
            ready = true;
        }

        @SaulAction(rejectOnFalse = true)
        public boolean retry() {
            if (attempts == 0) attempts = 0x100000001L;
            else if (attempts == 0x100000001L) attempts = 2;
            else ready = false;
            return false;
        }
    }

    static final class BrokenConstructor {
        private boolean ready;

        @SaulInit BrokenConstructor(boolean allow) {
            if (!allow) throw new Closed();
        }

        @SaulAction(rejectOnFalse = true)
        public boolean retry() { return false; }
    }

    static final class Closed extends RuntimeException {}
}
