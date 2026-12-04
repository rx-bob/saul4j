package dev.saul4j;

import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestTemplate;
import static org.junit.jupiter.api.Assertions.*;

final class AccountE2ETest {
    private static final String LAWS = "contracts/Account.laws.saul";
    private static final String PROOF = "contracts/Account.proof.saul";

    @Nested
    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    class CompliantAccount {
        @SaulSubject
        AccountService subject(@SaulInit long initial, long min) {
            return new AccountService(initial, min);
        }

        @TestTemplate
        void conforms() {}
    }

    @Test
    void rejectsProofThatShadowsLaws() throws IOException {
        String definition = "\ndef trusted(n: Nat) : Nat\n  n\nend\n";
        SaulVerificationException error = assertThrows(SaulVerificationException.class,
                () -> verify(AccountService.class, source(LAWS) + definition, source(PROOF) + definition));
        assertTrue(error.getMessage().contains("trust"), error.getMessage());
    }

    @Test
    void invalidModelProducesCounterexample() throws IOException {
        String broken = source(PROOF).replace(
                "    guard self.balance >= self.min_balance + amount, :insufficient_funds\n", "");
        SaulVerificationException error = assertThrows(SaulVerificationException.class,
                () -> verify(AccountService.class, source(LAWS), broken));
        assertTrue(error.getMessage().toLowerCase().contains("counterexample"), error.getMessage());
    }

    @Test
    void shrinksBoundaryBugToOneStep() throws IOException {
        List<?> steps = failingSteps(BoundaryBug.class);
        assertEquals(1, steps.size());
        assertTrue(steps.get(0).toString().contains("withdraw"));
    }

    @Test
    void shrinksFrozenAccountBugToTwoSteps() throws IOException {
        List<?> steps = failingSteps(FrozenBug.class);
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).toString().contains("freeze"));
        assertTrue(steps.get(1).toString().contains("withdraw"));
    }

    private static List<?> failingSteps(Class<?> type) throws IOException {
        String laws = source(LAWS);
        String proof = source(PROOF);
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> verify(type, laws, proof));
        String message = error.getMessage();
        assertTrue(message.contains("\nExpected: "), message);
        assertTrue(message.contains("\nActual: "), message);
        String trace = message.split("\nTrace: ", 2)[1].split("\n", 2)[0];
        return (List<?>) ((Map<?, ?>) JsonCodec.parse(bytes(trace))).get("steps");
    }

    private static void verify(Class<?> subject, String laws, String proof) {
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(subject))
                .verify(LAWS, bytes(laws), PROOF, bytes(proof), "Account", 42, 100, 20);
    }

    private static String source(String name) throws IOException {
        try (InputStream input = AccountE2ETest.class.getResourceAsStream("/" + name)) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static class AccountService {
        protected long balance;
        protected final long minBalance;
        protected boolean frozen;

        @SaulInit
        AccountService(long initial, long min) {
            if (initial < min) throw new IllegalArgumentException("below_minimum");
            balance = initial;
            minBalance = min;
        }

        public long getBalance() { return balance; }
        public long getMinBalance() { return minBalance; }
        public boolean isFrozen() { return frozen; }

        public void deposit(long amount) {
            if (frozen) throw new IllegalStateException("account_frozen");
            if (amount == 0) throw new IllegalArgumentException("zero_deposit");
            balance += amount;
        }

        public void withdraw(long amount) {
            if (frozen) throw new IllegalStateException("account_frozen");
            if (balance - minBalance < amount) throw new IllegalArgumentException("insufficient_funds");
            balance -= amount;
        }

        public void freeze() { frozen = true; }
    }

    static final class BoundaryBug extends AccountService {
        @SaulInit
        BoundaryBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (balance - minBalance == amount) throw new IllegalArgumentException("insufficient_funds");
            super.withdraw(amount);
        }
    }

    static final class FrozenBug extends AccountService {
        @SaulInit
        FrozenBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (balance - minBalance < amount) throw new IllegalArgumentException("insufficient_funds");
            balance -= amount;
        }
    }
}
