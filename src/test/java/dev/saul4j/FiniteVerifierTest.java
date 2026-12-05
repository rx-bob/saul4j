package dev.saul4j;

import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.verify.ExecutionProfile;
import dev.saul4j.internal.verify.FiniteVerifier;
import dev.saul4j.internal.verify.TransitionOracle;
import dev.saul4j.internal.verify.VerificationEvidence;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    void excludesNondeterministicModelFromFiniteVerificationButCanReplayItsChoices() {
        String laws = """
                machine Choice
                  field selected: Bool
                  init()
                  action pick()
                end
                """;
        String proof = """
                require "LAWS"
                implement Choice
                  def init(): StepResult(Choice)
                    StepResult.accepted(Choice.new(selected: false))
                  end
                  on pick() do
                    choose
                      self.with(selected: false)
                    or
                      self.with(selected: true)
                    end
                  end
                end
                """;
        try (TransitionOracle oracle = new TransitionOracle(NativeLoader.load(), "LAWS",
                laws.getBytes(StandardCharsets.UTF_8), "PROOF", proof.getBytes(StandardCharsets.UTF_8),
                "Choice", SelectSecondChoice.class, SelectSecondChoice.class)) {
            assertEquals(true, oracle.description().get("has_choice"));
            var profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
            var result = FiniteVerifier.verify(oracle, profile, FiniteVerifier.Options.defaults());
            assertEquals(FiniteVerifier.Status.UNSUPPORTED, result.status());
            assertFalse(result.frontierClosed());
            assertEquals(0, result.checkedInitializations());
            assertTrue(result.diagnostics().stream().anyMatch(message -> message.contains("nondeterministic Saul choices")));

            try (TransitionOracle.Replay replay = oracle.newReplay()) {
                assertTrue(replay.initialize(List.of()).matched());
                var pick = replay.step("pick", List.of());
                assertTrue(pick.matched(), () -> pick.verdict().toString());
                assertEquals(Map.of("selected", true), pick.observation().get("state"));
            }
        }
    }

    static final class SelectSecondChoice {
        private boolean selected;
        @SaulInit SelectSecondChoice() {}
        public void pick() { selected = true; }
    }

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
    void distinguishesCompleteAndRestrictedClosureFromPendingWork() {
        var complete = verifyRange(StableRange.class, FiniteVerifier.Options.defaults());
        assertEquals(FiniteVerifier.Status.VERIFIED, complete.status());
        assertEquals(2, complete.visitedStates());
        assertEquals(4, complete.checkedActions());
        assertTrue(complete.frontierClosed());

        var options = FiniteVerifier.Options.defaults().restrictRange("set", "value", BigInteger.ZERO, BigInteger.ZERO);
        var restricted = verifyRange(StableRange.class, options);
        assertEquals(FiniteVerifier.Status.BOUNDED, restricted.status());
        assertEquals(1, restricted.visitedStates());
        assertEquals(1, restricted.checkedActions());
        assertTrue(restricted.frontierClosed());
        assertEquals(false, restricted.domains().get("set").get("value").get("completeModelDomain"));

        var capped = verifyRange(StableRange.class, FiniteVerifier.Options.defaults().limits(1, 100));
        assertEquals(FiniteVerifier.Status.INCOMPLETE, capped.status());
        assertEquals(1, capped.visitedStates());
        assertEquals(2, capped.checkedActions());
        assertFalse(capped.frontierClosed());

        var stopped = verifyRange(StableRange.class, FiniteVerifier.Options.defaults().limits(10, 3));
        assertEquals(FiniteVerifier.Status.INCOMPLETE, stopped.status());
        assertEquals(3, stopped.workUsed());
        assertFalse(stopped.frontierClosed());
    }

    @Test
    void retainsMismatchOnLastAllowedAction() {
        var result = verifyRange(BrokenRange.class, FiniteVerifier.Options.defaults().limits(1, 5));
        assertEquals(FiniteVerifier.Status.MISMATCH, result.status());
        assertEquals(5, result.workUsed());
        assertEquals(2, result.checkedActions());
        assertEquals(Map.of("init_args", List.of(), "steps", List.of(
                Map.of("action", Map.of("name", "set", "args", List.of(BigInteger.ONE))))), result.trace());
    }

    private static FiniteVerifier.Result verifyRange(Class<?> subject, FiniteVerifier.Options options) {
        String source = """
                machine Range
                  field stored: Nat(0..1)
                  init()
                  action set(value: Nat(0..1))
                end

                implement Range
                  def init(): StepResult(Range)
                    StepResult.accepted(Range.new(stored: 0))
                  end

                  on set(value: Nat(0..1)) do
                    self.with(stored: value)
                  end
                end
                """;
        try (TransitionOracle oracle = new TransitionOracle(NativeLoader.load(), "Range.saul",
                source.getBytes(StandardCharsets.UTF_8), null, null, "Range", subject, subject)) {
            return FiniteVerifier.verify(oracle, ExecutionProfile.inspect(oracle.subject(), oracle.description()), options);
        }
    }

    static final class StableRange {
        private int stored;
        @SaulInit StableRange() {}
        public void set(int value) { stored = value; }
    }

    static final class BrokenRange {
        private int stored;
        @SaulInit BrokenRange() {}
        public void set(int value) {}
    }

    @Test
    void replaysThirdRetryFromPortableEvidence(@TempDir Path temp) throws IOException {
        var options = FiniteVerifier.Options.defaults().restrictBoolean("", "allow", true);
        Path evidence = temp.resolve("retry.json");
        try (TransitionOracle oracle = retry(BrokenRetry.class)) {
            var profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
            var result = FiniteVerifier.verify(oracle, profile, options);
            assertEquals(3, ((List<?>) result.trace().get("steps")).size());
            var witness = VerificationEvidence.reachable(oracle, result.domains(), result.trace());
            Map<?, ?> bytecode = (Map<?, ?>) witness.get("bytecode");
            Map<?, ?> hashes = (Map<?, ?>) bytecode.get("sha256");
            assertTrue(hashes.containsKey(Closed.class.getName()), "actual thrown subtype must be fingerprinted");
            VerificationEvidence.write(evidence, witness);
            var replay = VerificationEvidence.replay(evidence, oracle, options);
            assertEquals(VerificationEvidence.Status.CONFIRMED, replay.status, replay.detail);
            assertEquals("field_mismatch", replay.expected.get("kind"));
            assertEquals(VerificationEvidence.Status.UNCONFIRMED,
                    VerificationEvidence.replay(evidence, oracle, FiniteVerifier.Options.defaults()).status);

            var wrongTuple = Map.<String, Object>of("init_args", List.of(false), "steps", List.of());
            VerificationEvidence.write(evidence, VerificationEvidence.reachable(oracle, result.domains(), wrongTuple));
            replay = VerificationEvidence.replay(evidence, oracle, options);
            assertEquals(VerificationEvidence.Status.UNCONFIRMED, replay.status);
            assertTrue(replay.detail.contains("outside restricted domain"), replay.detail);
        }
    }

    @Test
    void refusesProfileFromAnotherOracle() {
        try (TransitionOracle correct = retry(StableRetry.class); TransitionOracle faulty = retry(BrokenRetry.class)) {
            var profile = ExecutionProfile.inspect(correct.subject(), correct.description());
            var failure = assertThrows(IllegalArgumentException.class, () -> FiniteVerifier.verify(faulty, profile));
            assertTrue(failure.getMessage().contains("different verification subject"), failure.getMessage());
        }
    }

    private static Map<String, Object> retryStep() {
        return Map.of("action", Map.of("name", "retry", "args", List.of()));
    }

    private static FiniteVerifier.Result verify(Class<?> subject) {
        try (TransitionOracle oracle = retry(subject)) {
            return FiniteVerifier.verify(oracle, ExecutionProfile.inspect(oracle.subject(), oracle.description()));
        }
    }

    private static TransitionOracle retry(Class<?> subject) {
        return new TransitionOracle(NativeLoader.load(), "Retry.saul", RETRY.getBytes(StandardCharsets.UTF_8),
                null, null, "Retry", subject, Mapping.class);
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(exception = RuntimeException.class, reason = "closed"),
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
