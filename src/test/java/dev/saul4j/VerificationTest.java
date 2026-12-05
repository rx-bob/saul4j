package dev.saul4j;

import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.verify.TransitionOracle;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VerificationTest {
    @Test
    void matchesWithdrawalAtMinimumAndPreservesProjectedStateOnRejection() throws IOException {
        try (TransitionOracle oracle = account(Account.class);
             TransitionOracle.Replay replay = oracle.newReplay()) {
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) oracle.description().get("types")).clear());
            assertEquals("(JJ)V", oracle.subject().constructorDescriptor());
            assertEquals("(J)V", oracle.subject().actionDescriptors().get("withdraw"));
            assertTrue(replay.initialize(List.of(100, 20)).matched());
            var exact = replay.step("withdraw", List.of(80));
            assertTrue(exact.matched(), () -> exact.verdict().toString());
            assertTrue(exact.accepted());
            assertEquals(Map.of("balance", 20L, "min_balance", 20L, "frozen", false), exact.modelState());
            var rejected = replay.step("withdraw", List.of(1));
            assertTrue(rejected.matched(), () -> rejected.verdict().toString());
            assertFalse(rejected.accepted());
            assertEquals("insufficient_funds", rejected.observation().get("reason"));
            assertEquals(exact.modelState(), rejected.modelState());
        }
    }

    @Test
    void detectsMutationBeforeRejection() throws IOException {
        try (TransitionOracle oracle = account(MutatingAccount.class);
             TransitionOracle.Replay replay = oracle.newReplay()) {
            assertTrue(replay.initialize(List.of(20, 20)).matched());
            var rejected = replay.step("withdraw", List.of(1));
            assertFalse(rejected.matched());
            assertEquals("insufficient_funds", rejected.observation().get("reason"));
            assertEquals("field_mismatch", rejected.verdict().get("kind"));
            assertEquals(List.of("balance"), rejected.verdict().get("field_path"));
            assertEquals(20L, rejected.verdict().get("expected"));
            assertEquals(19L, rejected.verdict().get("actual"));
        }
    }

    @Test
    void reportsProjectedStateOutsideTheModelType() throws IOException {
        try (TransitionOracle oracle = account(MutatingAccount.class);
             TransitionOracle.Replay replay = oracle.newReplay()) {
            assertTrue(replay.initialize(List.of(0, 0)).matched());
            var rejected = replay.step("withdraw", List.of(1));
            assertFalse(rejected.matched());
            assertEquals("invalid_observation", rejected.verdict().get("kind"));
            assertEquals("InvalidValue", rejected.verdict().get("error"));
            assertEquals(-1L, ((Map<?, ?>) rejected.observation().get("state")).get("balance"));
        }
    }

    @Test
    void matchesDeclaredRejectedSuccessorAndContinuesFromIt() {
        String source = """
                machine Switch
                  field active: Bool
                  init()
                  action clear()
                  action activate()
                end

                implement Switch
                  def init() : StepResult(Switch)
                    StepResult.accepted(Switch.new(active: true))
                  end

                  on clear() do
                    reject :cleared, self.with(active: false)
                  end

                  on activate() do
                    guard not self.active, :already_active
                    self.with(active: true)
                  end
                end
                """;
        try (TransitionOracle oracle = new TransitionOracle(NativeLoader.load(), "Switch.saul",
                     source.getBytes(StandardCharsets.UTF_8), null, null, "Switch", Switch.class, Switch.class);
             TransitionOracle.Replay replay = oracle.newReplay()) {
            assertTrue(replay.initialize(List.of()).matched());
            var rejected = replay.step("clear", List.of());
            assertTrue(rejected.matched(), () -> rejected.verdict().toString());
            assertFalse(rejected.accepted());
            assertEquals("cleared", rejected.observation().get("reason"));
            assertEquals(Map.of("active", false), rejected.modelState());
            var activated = replay.step("activate", List.of());
            assertTrue(activated.matched(), () -> activated.verdict().toString());
            assertTrue(activated.accepted());
        }
    }

    @Test
    void bindingAmbiguityNamesConflictingMethods() {
        var failure = assertThrows(IllegalArgumentException.class, () -> account(AmbiguousAccount.class));
        assertTrue(failure.getMessage().contains("Ambiguous action 'withdraw'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("withdraw(long)"), failure.getMessage());
        assertTrue(failure.getMessage().contains("remove(long)"), failure.getMessage());
    }

    private static TransitionOracle account(Class<?> subjectType) throws IOException {
        String laws = "contracts/Account.laws.saul";
        String proof = "contracts/Account.proof.saul";
        return new TransitionOracle(NativeLoader.load(), laws, resource(laws), proof, resource(proof),
                "Account", subjectType, AccountMapping.class);
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream input = VerificationTest.class.getResourceAsStream("/" + name)) {
            return input.readAllBytes();
        }
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(exception = Denied.class, reason = "below_minimum"),
            @SaulContract.Rejection(action = "withdraw", exception = Denied.class, reason = "insufficient_funds")
    })
    static final class AccountMapping {}

    static final class Account {
        private long balance;
        private final long minBalance;
        private boolean frozen;

        @SaulInit Account(long initial, long minimum) {
            if (initial < minimum) throw new Denied();
            balance = initial;
            minBalance = minimum;
        }

        public void withdraw(long amount) {
            if (balance - minBalance < amount) throw new Denied();
            balance -= amount;
        }

        public void deposit(long amount) { balance += amount; }
        public void freeze() { frozen = true; }
    }

    static final class MutatingAccount {
        private long balance;
        private final long minBalance;
        private boolean frozen;

        @SaulInit MutatingAccount(long initial, long minimum) {
            balance = initial;
            minBalance = minimum;
        }

        public void withdraw(long amount) {
            balance -= amount;
            if (balance < minBalance) throw new Denied();
        }

        public void deposit(long amount) { balance += amount; }
        public void freeze() { frozen = true; }
    }

    static final class AmbiguousAccount {
        @SaulInit AmbiguousAccount(long initial, long minimum) {}
        public void withdraw(long amount) {}
        @SaulAction("withdraw") void remove(long amount) {}
        public void deposit(long amount) {}
        public void freeze() {}
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(action = "clear", exception = Denied.class, reason = "cleared"),
            @SaulContract.Rejection(action = "activate", exception = Denied.class, reason = "already_active")
    })
    static final class Switch {
        private boolean active;

        @SaulInit Switch() { active = true; }

        public void clear() {
            active = false;
            throw new Denied();
        }

        public void activate() {
            if (active) throw new Denied();
            active = true;
        }
    }

    static final class Denied extends RuntimeException {}
}
