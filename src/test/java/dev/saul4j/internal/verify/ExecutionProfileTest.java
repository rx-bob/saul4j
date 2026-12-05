package dev.saul4j.internal.verify;

import dev.saul4j.SaulContract;
import dev.saul4j.SaulInit;
import dev.saul4j.SaulRejectionCode;
import dev.saul4j.internal.NativeLoader;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ExecutionProfileTest {
    private static final Map<String, Object> DESCRIPTION = Map.of(
            "ok", true, "schema_version", Map.of("major", 1L), "machine", "Profile", "has_choice", false,
            "types", List.of(
                    Map.of("id", 1L, "kind", "scalar", "name", "Nat"),
                    Map.of("id", 2L, "kind", "record", "fields", List.of(Map.of("name", "balance", "type", 1L))),
                    Map.of("id", 3L, "kind", "sum", "constructors", List.of(Map.of(
                            "name", "step", "arguments", List.of(Map.of("name", "amount", "type", 1L)))))),
            "state_type", 2L, "action_type", 3L, "init", List.of(Map.of("name", "balance", "type", 1L)));

    @Test
    void includesPrivateInheritedStateAndUsesSignedRepresentableInputDomain() {
        ExecutionProfile profile = profile(Closed.class);
        assertTrue(profile.classEligible(), profile.classProblems().toString());
        assertEquals(Set.of("hidden", "balance"), profile.concreteFields().stream().map(Field::getName)
                .collect(Collectors.toSet()));
        InputDomain domain = profile.actionDomains("step").get("amount");
        assertEquals(BigInteger.ZERO, domain.minimum());
        assertEquals(BigInteger.valueOf(Integer.MAX_VALUE), domain.maximum());
        assertEquals(Integer.MAX_VALUE, domain.toJava(BigInteger.valueOf(Integer.MAX_VALUE)));
        assertFalse(domain.fullModelDomain());
        assertFalse(domain.contains(-1));
        assertThrows(IllegalArgumentException.class, () -> domain.toJava(-1));
        assertTrue(profile.assumptions().stream().anyMatch(assumption -> assumption.contains("sequentially")));
    }

    @Test
    void boundedSignedDomainIsCompleteWhenBothEndsFit() {
        InputDomain domain = InputDomain.of(byte.class,
                Map.of("kind", "scalar", "name", "Int", "bounds", Map.of("lower", -1L, "upper", 1L)));
        assertTrue(domain.fullModelDomain());
        assertEquals((byte) -1, domain.toJava(BigInteger.ONE.negate()));
        assertEquals(BigInteger.ONE.negate(), domain.toModel((byte) -1));
        assertFalse(domain.contains(2));
    }

    @Test
    void extraConstructorAndSetterBlockClassClaimButLeaveScopedMethodEligible() {
        ExecutionProfile profile = profile(Open.class);
        assertFalse(profile.classEligible());
        assertTrue(profile.actionProblems("step").isEmpty());
        assertTrue(profile.classProblems().stream().anyMatch(problem -> problem.contains("unbound constructor")));
        assertTrue(profile.classProblems().stream().anyMatch(problem -> problem.contains("setBalance")));
    }

    @Test
    void reportsTransitiveExternalCallWithItsLocation() {
        String problem = profile(Clock.class).actionProblems("step").get(0);
        assertTrue(problem.contains("readClock"), problem);
        assertTrue(problem.contains("java.lang.System.nanoTime"), problem);
        assertTrue(problem.contains("instruction ") && problem.contains("line "), problem);
    }

    @Test
    void rejectsStaticCounterBackwardBranchAndRecursion() {
        assertTrue(profile(StaticCounter.class).actionProblems("step").get(0).contains("static field"));
        assertTrue(profile(Loop.class).actionProblems("step").get(0).contains("backward branch"));
        assertTrue(profile(Recursive.class).actionProblems("step").get(0).contains("recursive call"));
    }

    @Test
    void allowsRecognizedRejectionAndOrdinaryArithmeticWithJvmOverflow() {
        ExecutionProfile profile = profile(WithRejection.class);
        assertTrue(profile.classEligible(), profile.classProblems().toString());
    }

    @Test
    void reportsUnmodeledArithmeticExceptionOnLegalInput() {
        var source = """
                machine Profile
                  field balance: Nat
                  init(balance: Nat)
                  action apply(amount: Nat)
                end
                implement Profile
                  def init(balance: Nat) : StepResult(Profile)
                    StepResult.accepted(Profile.new(balance: balance))
                  end
                  on apply(amount: Nat) do
                    self.with(balance: self.balance + amount)
                  end
                end
                """;
        try (TransitionOracle oracle = new TransitionOracle(NativeLoader.load(), "Profile.saul",
                     source.getBytes(StandardCharsets.UTF_8), null, null, "Profile", Divide.class, Divide.class);
             TransitionOracle.Replay replay = oracle.newReplay()) {
            ExecutionProfile profile = ExecutionProfile.inspect(oracle.subject(), oracle.description());
            assertTrue(profile.actionProblems("apply").isEmpty());
            assertTrue(profile.actionDomains("apply").get("amount").contains(0));
            assertTrue(replay.initialize(List.of(1)).matched());
            TransitionOracle.Result unexpected = replay.step("apply", List.of(0));
            assertEquals("host_crash", unexpected.verdict().get("kind"));
            assertInstanceOf(ArithmeticException.class, unexpected.cause());
        }
    }

    private static ExecutionProfile profile(Class<?> type) {
        return ExecutionProfile.inspect(VerificationSubject.resolve(type, type, DESCRIPTION), DESCRIPTION);
    }

    static class Parent {
        private boolean hidden = true;

        final boolean hidden() {
            return hidden;
        }
    }

    static final class Closed extends Parent {
        private int balance;

        @SaulInit Closed(int balance) { this.balance = balance; }
        public void step(int amount) { if (hidden()) balance += amount; }
    }

    static final class Open {
        private int balance;

        @SaulInit Open(int balance) { this.balance = balance; }
        public Open() { this(0); }
        public void step(int amount) { balance += amount; }
        public void setBalance(int amount) { balance = amount; }
    }

    static final class Clock {
        private int balance;

        @SaulInit Clock(int balance) { this.balance = balance; }
        public void step(int amount) { if (readClock() != 0) balance += amount; }
        private long readClock() { return System.nanoTime(); }
    }

    static final class StaticCounter {
        private static int calls;
        private int balance;

        @SaulInit StaticCounter(int balance) { this.balance = balance; }
        public void step(int amount) { balance += amount + calls++; }
    }

    static final class Loop {
        private int balance;

        @SaulInit Loop(int balance) { this.balance = balance; }
        public void step(int amount) { while (amount-- > 0) balance++; }
    }

    static final class Divide {
        private int balance;

        @SaulInit Divide(int balance) { this.balance = balance; }
        public void apply(int amount) { balance /= amount; }
    }

    static final class Recursive {
        private int balance;

        @SaulInit Recursive(int balance) { this.balance = balance; }
        public void step(int amount) { if (amount > 0) step(amount - 1); }
    }

    @SaulContract(rejections = @SaulContract.Rejection(
            action = "step", reason = "zero", exception = CodedRejection.class, code = "ZERO"))
    static final class WithRejection {
        private int balance;

        @SaulInit WithRejection(int balance) { this.balance = balance; }
        public void step(int amount) {
            if (amount == 0) throw new CodedRejection("ZERO");
            balance += amount;
        }
    }

    static final class CodedRejection extends IllegalArgumentException implements SaulRejectionCode {
        private final String code;

        CodedRejection(String code) { super(code); this.code = code; }
        @Override public String rejectionCode() { return code; }
    }
}
