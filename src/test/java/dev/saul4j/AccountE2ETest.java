package dev.saul4j;

import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import dev.saul4j.junit.SaulExtension;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtensionContext;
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
    void shrinksBoundaryBugToOneStep() {
        SaulConformanceException error = conformanceFailure(BoundaryBug.class);
        assertEquals("status_mismatch", error.getViolation().getKind());
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
        assertEquals("exact withdrawal denied", error.getCause().getMessage());
        List<?> steps = failingSteps(error.getViolation());
        assertEquals(1, steps.size());
        assertTrue(steps.get(0).toString().contains("withdraw"));
    }

    @Test
    void shrinksFrozenAccountBugToTwoSteps() {
        List<?> steps = failingSteps(conformanceFailure(FrozenBug.class).getViolation());
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).toString().contains("freeze"));
        assertTrue(steps.get(1).toString().contains("withdraw"));
    }

    @Test
    void treatsAnnotatedExceptionMessagesAsHostDiagnostics() {
        SaulVerifier.verify(HumanRejection.class);
    }

    @Test
    void reportsNativeBalanceVerdict() {
        SaulConformanceException error = conformanceFailure(WrongBalance.class);
        SaulViolation violation = error.getViolation();
        assertEquals("field_mismatch", violation.getKind());
        assertEquals("init", violation.getAction());
        assertEquals("init", violation.getLocation());
        assertEquals("Account", violation.getMachine());
        assertEquals(42, violation.getSeed());
        assertEquals(List.of("balance"), violation.getFieldPath());
        assertEquals(((Long) violation.getExpected()) + 1, violation.getActual());
        assertTrue(violation.getLawName().isEmpty());
        assertTrue(violation.getOriginalTrace().containsKey("init_args"));
        assertThrows(UnsupportedOperationException.class, violation.getOriginalTrace()::clear);
        assertThrows(UnsupportedOperationException.class,
                () -> ((List<?>) violation.getBestTrace().get("init_args")).clear());
        assertNull(error.getCause());
    }

    @Test
    void junitAndPublicVerificationReportTheSameViolation() {
        WrongBalance fixture = new WrongBalance(1, 0);
        ExtensionContext.Store store = (ExtensionContext.Store) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { ExtensionContext.Store.class },
                (proxy, method, args) -> {
                    if (!"getOrComputeIfAbsent".equals(method.getName())) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    @SuppressWarnings("unchecked")
                    Function<Object, Object> compute = (Function<Object, Object>) args[1];
                    return compute.apply(args[0]);
                });
        ExtensionContext context = (ExtensionContext) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { ExtensionContext.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getRequiredTestClass" -> fixture.getClass();
                    case "getRequiredTestInstance" -> fixture;
                    case "getRoot" -> proxy;
                    case "getStore" -> store;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        SaulViolation direct = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture)).getViolation();
        SaulViolation junit = assertThrows(SaulConformanceException.class,
                () -> new SaulExtension().beforeEach(context)).getViolation();
        assertEquals(direct.getKind(), junit.getKind());
        assertEquals(direct.getAction(), junit.getAction());
        assertEquals(direct.getFieldPath(), junit.getFieldPath());
        assertEquals(direct.getExpected(), junit.getExpected());
        assertEquals(direct.getActual(), junit.getActual());
        assertEquals(direct.getBestTrace(), junit.getBestTrace());
    }

    @Test
    void carriesJavaCrashCause() {
        SaulConformanceException error = conformanceFailure(CrashOnRead.class);
        assertEquals("host_crash", error.getViolation().getKind());
        assertInstanceOf(UnsupportedOperationException.class, error.getCause());
        assertEquals("balance read failed", error.getCause().getMessage());
    }

    @Test
    void closesFreshReplayResourcesAcrossConcurrentRuns() throws Exception {
        ScopedFixture fixture = new ScopedFixture(null, false);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> SaulVerifier.verify(fixture));
            var second = executor.submit(() -> SaulVerifier.verify(fixture));
            first.get();
            second.get();
        }
        SaulVerifier.verify(fixture);
        assertEquals(12, fixture.events.size());
        fixture.assertClosedInReverseOrder();
    }

    @Test
    void closesResourcesFromFailedInitializationAndShrinkAttempts() {
        ScopedFixture fixture = new ScopedFixture("init", false);
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture));
        assertEquals("init", error.getViolation().getAction());
        assertEquals("initialization failed", error.getCause().getMessage());
        assertTrue(fixture.events.size() > 1);
        fixture.assertClosedInReverseOrder();
    }

    @Test
    void closesResourcesAfterActionFailure() {
        ScopedFixture fixture = new ScopedFixture("action", false);
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture));
        assertEquals("host_crash", error.getViolation().getKind());
        assertEquals("action failed", error.getCause().getMessage());
        fixture.assertClosedInReverseOrder();
    }

    @Test
    void preservesInitializationFailureWhenCleanupAlsoFails() {
        ScopedFixture fixture = new ScopedFixture("init", true);
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture));
        assertEquals("initialization failed", error.getCause().getMessage());
        assertEquals(1, error.getSuppressed().length);
        assertEquals("cleanup failed", error.getSuppressed()[0].getMessage());
        fixture.assertClosedInReverseOrder();
    }

    @Test
    void preservesOriginalViolationWhenShrinkCandidateCleanupFails() {
        ScopedFixture fixture = new ScopedFixture("firstInit", count -> count == 2);
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture));
        SaulViolation violation = error.getViolation();
        assertEquals("host_crash", violation.getKind());
        assertEquals(violation.getOriginalTrace(), violation.getBestTrace());
        assertEquals("initialization failed", error.getCause().getMessage());
        assertEquals(1, error.getSuppressed().length);
        assertEquals("cleanup failed", error.getSuppressed()[0].getMessage());
        assertInstanceOf(AssertionError.class, error.getSuppressed()[0]);
        assertEquals(2, fixture.events.size());
        fixture.assertClosedInReverseOrder();
    }

    @Test
    void reportsCleanupFailureAfterSuccessfulReplay() {
        ScopedFixture fixture = new ScopedFixture(null, true);
        SaulVerificationException error = assertThrows(SaulVerificationException.class,
                () -> SaulVerifier.verify(fixture));
        assertEquals("cleanup failed", error.getCause().getMessage());
        fixture.assertClosedInReverseOrder();
    }

    private static SaulConformanceException conformanceFailure(Class<?> type) {
        return assertThrows(SaulConformanceException.class, () -> SaulVerifier.verify(type));
    }

    private static List<?> failingSteps(SaulViolation violation) {
        return (List<?>) violation.getBestTrace().get("steps");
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

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 4, maxSteps = 20, seed = 42)
    static final class ScopedFixture {
        final Collection<List<String>> events = new ConcurrentLinkedQueue<>();
        final String failureStage;
        final AtomicInteger replayCount = new AtomicInteger();
        final IntPredicate failCleanup;

        ScopedFixture(String failureStage, boolean failCleanup) {
            this(failureStage, count -> failCleanup);
        }

        ScopedFixture(String failureStage, IntPredicate failCleanup) {
            this.failureStage = failureStage;
            this.failCleanup = failCleanup;
        }

        @SaulSubject
        AccountService subject(long initial, long min, SaulReplayScope scope) {
            int index = replayCount.incrementAndGet();
            List<String> replay = new ArrayList<>();
            events.add(replay);
            replay.add("open store");
            AutoCloseable store = scope.register(() -> replay.add("close store"));
            scope.register(store);
            replay.add("open transaction");
            scope.register(() -> {
                replay.add("close transaction");
                if (failCleanup.test(index)) {
                    if ("firstInit".equals(failureStage)) throw new AssertionError("cleanup failed");
                    throw new IOException("cleanup failed");
                }
            });
            if ("init".equals(failureStage) || ("firstInit".equals(failureStage) && index == 1)) {
                throw new UnsupportedOperationException("initialization failed");
            }
            if ("action".equals(failureStage)) return new ActionCrash(initial, min);
            return new AccountService(initial, min);
        }

        void assertClosedInReverseOrder() {
            assertFalse(events.isEmpty());
            for (List<String> replay : events) {
                assertEquals(List.of("open store", "open transaction", "close transaction", "close store"), replay);
            }
        }
    }

    static final class ActionCrash extends AccountService {
        ActionCrash(long initial, long min) { super(initial, min); }
        @Override public void deposit(long amount) { throw failure(); }
        @Override public void withdraw(long amount) { throw failure(); }
        @Override public void freeze() { throw failure(); }
        private UnsupportedOperationException failure() { return new UnsupportedOperationException("action failed"); }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class WrongBalance extends AccountService {
        @SaulInit
        WrongBalance(long initial, long min) { super(initial, min); }

        @Override public long getBalance() { return super.getBalance() + 1; }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class CrashOnRead extends AccountService {
        @SaulInit
        CrashOnRead(long initial, long min) { super(initial, min); }

        @Override public long getBalance() { throw new UnsupportedOperationException("balance read failed"); }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class HumanRejection extends AccountService {
        @SaulInit
        HumanRejection(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            try {
                super.withdraw(amount);
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                throw new IllegalArgumentException("Withdrawal denied by the account service", rejected);
            }
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class BoundaryBug extends AccountService {
        @SaulInit
        BoundaryBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (balance - minBalance == amount) throw new IllegalArgumentException("exact withdrawal denied");
            super.withdraw(amount);
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class FrozenBug extends AccountService {
        @SaulInit
        FrozenBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (balance - minBalance < amount) throw new IllegalArgumentException("insufficient_funds");
            balance -= amount;
        }
    }
}
