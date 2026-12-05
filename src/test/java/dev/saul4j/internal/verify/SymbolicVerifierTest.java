package dev.saul4j.internal.verify;

import dev.saul4j.SaulContract;
import dev.saul4j.SaulInit;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeLoader;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.saul4j.internal.verify.SymbolicVerifier.Difference;
import static dev.saul4j.internal.verify.SymbolicVerifier.Status;
import static org.junit.jupiter.api.Assertions.*;

final class SymbolicVerifierTest {
    @Test
    void exactMinimumMutantFailsAndCorrectWithdrawalProves() throws Throwable {
        try (TransitionOracle correct = account(Account.class, AccountMapping.class);
             TransitionOracle faulty = account(ExactMinimumBug.class, AccountMapping.class)) {
            var proof = verifier(correct).method("withdraw");
            assertEquals(Status.VERIFIED, proof.status(), proof::detail);
            assertEquals(BigInteger.ZERO, proof.inputDomains().get("amount").minimum());
            assertEquals(BigInteger.valueOf(Long.MAX_VALUE), proof.inputDomains().get("amount").maximum());
            assertFalse(proof.assumptions().isEmpty());

            var failure = verifier(faulty).method("withdraw");
            assertEquals(Status.COUNTEREXAMPLE, failure.status(), failure::detail);
            assertEquals(Difference.STATUS, failure.difference());
            BigInteger balance = (BigInteger) field(faulty, failure, "balance");
            BigInteger minimum = (BigInteger) field(faulty, failure, "min_balance");
            assertEquals(minimum, balance.subtract((BigInteger) failure.inputs().getFirst()));
            independentlyReplay(faulty, failure);
        }
    }

    @Test
    void overflowWrongReasonAndMutationOnRejectionAreDistinctCounterexamples() throws Throwable {
        try (TransitionOracle correct = account(Account.class, AccountMapping.class);
             TransitionOracle wrongReason = account(Account.class, WrongReasonMapping.class);
             TransitionOracle mutates = account(MutatesOnRejection.class, AccountMapping.class)) {
            var overflow = verifier(correct).method("deposit");
            assertEquals(Status.COUNTEREXAMPLE, overflow.status(), overflow::detail);
            assertEquals(Difference.STATE, overflow.difference());
            var balance = (BigInteger) field(correct, overflow, "balance");
            assertTrue(balance.add((BigInteger) overflow.inputs().getFirst())
                    .compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
            independentlyReplay(correct, overflow);

            var reason = verifier(wrongReason).method("withdraw");
            assertEquals(Status.COUNTEREXAMPLE, reason.status(), reason::detail);
            assertEquals(Difference.REASON, reason.difference());
            independentlyReplay(wrongReason, reason);

            var mutation = verifier(mutates).method("withdraw");
            assertEquals(Status.COUNTEREXAMPLE, mutation.status(), mutation::detail);
            assertEquals(Difference.STATE, mutation.difference());
            assertEquals("rejected", mutation.predictedModel().get("status"));
            independentlyReplay(mutates, mutation);
        }
    }

    @Test
    void distinguishesTimeoutAndEmptyPrecondition(@TempDir Path temp) throws IOException {
        Path stalledSolver = temp.resolve("stalled-solver");
        Files.writeString(stalledSolver, "#!/bin/sh\nexec sleep 10\n");
        assertTrue(stalledSolver.toFile().setExecutable(true));
        try (TransitionOracle correct = account(Account.class, AccountMapping.class)) {
            var timeout = new SymbolicVerifier(correct, stalledSolver.toString(), 100).method("withdraw");
            assertEquals(Status.TIMEOUT, timeout.status(), timeout::detail);
            Path unknownSolver = temp.resolve("unknown-solver");
            Files.writeString(unknownSolver, "#!/bin/sh\nif [ \"$1\" = -version ]; then echo 'Z3 version "
                    + Smt.VERSION + " - 64 bit'; else printf '%s\\n' unknown '(:reason-unknown \"timeout\")'; fi\n");
            assertTrue(unknownSolver.toFile().setExecutable(true));
            var timedQuery = new SymbolicVerifier(correct, unknownSolver.toString(), 10000).method("withdraw");
            assertEquals(Status.TIMEOUT, timedQuery.status(), timedQuery::detail);
            Files.writeString(unknownSolver, Files.readString(unknownSolver).replace("\"timeout\"", "\"incomplete\""));
            var unknown = new SymbolicVerifier(correct, unknownSolver.toString(), 10000).method("withdraw");
            assertEquals(Status.UNKNOWN, unknown.status(), unknown::detail);
            var missing = new SymbolicVerifier(correct, "/missing/saul-test-solver", 10000).method("withdraw");
            assertEquals(Status.SOLVER_FAILURE, missing.status(), missing::detail);
        }
        try (TransitionOracle empty = oracle("Empty", """
                machine Empty
                  field active: Bool
                  init()
                  action touch()
                  invariant :no_state do |q: Empty|
                    false
                  end
                end
                implement Empty
                  def init() : StepResult(Empty)
                    StepResult.rejected(:disabled)
                  end
                  on touch() do
                    reject :disabled
                  end
                end
                proof :no_state do
                  init do
                    qed
                  end
                  step do |q, act, ih|
                    case act
                    when EmptyAction.touch then qed
                    end
                  end
                end
                """, Empty.class, Empty.class)) {
            var result = verifier(empty).method("touch");
            assertEquals(Status.VACUOUS, result.status(), result::detail);
        }
    }

    @Test
    void leavesCustomExceptionConstructionUnverified() throws IOException {
        try (TransitionOracle oracle = account(CustomRejectionAccount.class, CustomRejectionMapping.class)) {
            var result = verifier(oracle).method("withdraw");
            assertEquals(Status.UNSUPPORTED, result.status(), result::detail);
            assertTrue(result.detail().contains("unsupported symbolic rejection constructor"), result::detail);
        }
    }

    @Test
    void constructorAndAllActionsMustProveForTheSameClosedClass() throws IOException {
        try (TransitionOracle healthy = oracle("Quota", QUOTA, Quota.class, QuotaMapping.class);
             TransitionOracle broken = oracle("Quota", QUOTA, BrokenConstructor.class, QuotaMapping.class);
             TransitionOracle account = account(Account.class, AccountMapping.class)) {
            var sequence = verifier(healthy).verifyClass();
            assertEquals(Status.VERIFIED, sequence.status(), sequence::detail);
            assertEquals(SymbolicVerifier.Scope.CLASS, sequence.scope());
            assertEquals(2, sequence.obligations().size());
            assertTrue(sequence.obligations().stream().allMatch(SymbolicVerifier.Result::verified));

            var constructor = verifier(broken).verifyClass();
            assertEquals(Status.COUNTEREXAMPLE, constructor.status(), constructor::detail);
            assertEquals(SymbolicVerifier.Scope.CONSTRUCTOR, constructor.obligations().getFirst().scope());
            assertEquals(Status.COUNTEREXAMPLE, constructor.obligations().getFirst().status());
            assertTrue(constructor.obligations().get(1).verified());

            var sibling = verifier(account).verifyClass();
            assertEquals(Status.COUNTEREXAMPLE, sibling.status(), sibling::detail);
            assertTrue(sibling.obligations().stream().anyMatch(x -> "withdraw".equals(x.action()) && x.verified()));
            assertTrue(sibling.obligations().stream().anyMatch(x -> "deposit".equals(x.action()) && !x.verified()));
        }
    }

    @Test
    void hiddenBooleanBeginsUnconstrainedForAMethodProof() throws IOException {
        try (TransitionOracle oracle = oracle("Quota", QUOTA, HiddenQuota.class, QuotaMapping.class)) {
            var result = verifier(oracle).verifyClass();
            assertEquals(Status.COUNTEREXAMPLE, result.status(), result::detail);
            assertTrue(result.obligations().getFirst().verified());
            var method = result.obligations().get(1);
            assertEquals(Boolean.FALSE, method.preState().get(HiddenQuota.class.getName() + ".initialized"));
        }
    }

    private static SymbolicVerifier verifier(TransitionOracle oracle) throws IOException {
        return new SymbolicVerifier(oracle, solver(), 10000);
    }

    private static String solver() throws IOException {
        String executable = System.getProperty("saul4j.test.solver", "z3");
        Process process;
        try {
            process = new ProcessBuilder(executable, "-version").start();
        } catch (IOException unavailable) {
            Assumptions.assumeTrue(false, "Z3 " + Smt.VERSION + " is unavailable");
            throw unavailable;
        }
        String version = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Assumptions.assumeTrue(version.startsWith("Z3 version " + Smt.VERSION + " "), version);
        return executable;
    }

    private static Object field(TransitionOracle oracle, SymbolicVerifier.Result result, String name) {
        return result.preState().get(ExecutionProfile.fieldId(oracle.subject().projectedFields().get(name)));
    }

    private static void independentlyReplay(TransitionOracle oracle, SymbolicVerifier.Result failure) throws Throwable {
        Map<String, Object> pre = new LinkedHashMap<>();
        oracle.subject().projectedFields().keySet().forEach(name -> pre.put(name, field(oracle, failure, name)));
        var subject = oracle.subject().initialize(List.of(pre.get("balance"), pre.get("min_balance")), null).getState();
        oracle.subject().projectedFields().get("frozen").set(subject, pre.get("frozen"));
        var result = oracle.subject().step(subject, failure.action(), failure.inputs());
        assertEquals(normalized(failure.predictedJava()),
                JsonCodec.parse(oracle.subject().observation(result, subject, pre.keySet())));
        assertEquals(normalized(failure.predictedModel()),
                normalized(nativeAccountStep(pre, failure.action(), failure.inputs())));
        assertNotEquals(normalized(failure.predictedModel()), normalized(failure.predictedJava()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nativeAccountStep(Map<String, Object> state, String action, List<?> inputs)
            throws IOException {
        var backend = NativeLoader.load();
        byte[] machine = "Account".getBytes(StandardCharsets.UTF_8);
        long bundle = backend.bundleCompile("Account.laws.saul".getBytes(StandardCharsets.UTF_8), resource("laws"),
                "Account.proof.saul".getBytes(StandardCharsets.UTF_8), resource("proof"));
        assertNotEquals(0, bundle);
        try {
            var outcome = (Map<String, Object>) JsonCodec.parse(backend.machineStep(bundle, machine,
                    JsonCodec.write(state), JsonCodec.write(Map.of("name", action, "args", inputs))));
            assertTrue(outcome.containsKey("status"), outcome::toString);
            if ("rejected".equals(outcome.get("status"))) outcome.putIfAbsent("state", state);
            return outcome;
        } finally {
            backend.bundleFree(bundle);
        }
    }

    private static Object normalized(Map<String, Object> outcome) {
        return JsonCodec.parse(JsonCodec.write(outcome));
    }

    private static TransitionOracle account(Class<?> subject, Class<?> mapping) throws IOException {
        return new TransitionOracle(NativeLoader.load(), "Account.laws.saul", resource("laws"),
                "Account.proof.saul", resource("proof"), "Account", subject, mapping);
    }

    private static TransitionOracle oracle(String machine, String source, Class<?> subject, Class<?> mapping) {
        return new TransitionOracle(NativeLoader.load(), machine + ".saul", source.getBytes(StandardCharsets.UTF_8),
                "", null, machine, subject, mapping);
    }

    private static byte[] resource(String role) throws IOException {
        try (InputStream input = SymbolicVerifierTest.class.getResourceAsStream("/contracts/Account." + role + ".saul")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(exception = IllegalArgumentException.class, reason = "below_minimum"),
            @SaulContract.Rejection(action = "deposit", exception = IllegalArgumentException.class, reason = "zero_deposit"),
            @SaulContract.Rejection(action = "deposit", exception = IllegalStateException.class, reason = "account_frozen"),
            @SaulContract.Rejection(action = "withdraw", exception = IllegalArgumentException.class, reason = "insufficient_funds"),
            @SaulContract.Rejection(action = "withdraw", exception = IllegalStateException.class, reason = "account_frozen")
    })
    static final class AccountMapping {}

    @SaulContract(rejections = {
            @SaulContract.Rejection(action = "withdraw", exception = IllegalArgumentException.class, reason = "different_reason"),
            @SaulContract.Rejection(action = "withdraw", exception = IllegalStateException.class, reason = "account_frozen")
    })
    static final class WrongReasonMapping {}

    static final class Account {
        private long balance;
        private final long minBalance;
        private boolean frozen;

        @SaulInit Account(long initial, long minimum) {
            if (initial < minimum) throw new IllegalArgumentException();
            balance = initial;
            minBalance = minimum;
        }
        public void withdraw(long amount) {
            if (frozen) throw new IllegalStateException();
            if (balance - minBalance < amount) throw new IllegalArgumentException();
            balance -= amount;
        }
        public void deposit(long amount) {
            if (frozen) throw new IllegalStateException();
            if (amount == 0) throw new IllegalArgumentException();
            balance += amount;
        }
        public void freeze() { frozen = true; }
    }

    static final class ExactMinimumBug {
        private long balance;
        private final long minBalance;
        private boolean frozen;

        @SaulInit ExactMinimumBug(long initial, long minimum) {
            balance = initial;
            minBalance = minimum;
        }
        public void withdraw(long amount) {
            if (frozen) throw new IllegalStateException();
            if (balance - minBalance <= amount) throw new IllegalArgumentException();
            balance -= amount;
        }
        public void deposit(long amount) {}
        public void freeze() { frozen = true; }
    }

    static final class MutatesOnRejection {
        private long balance;
        private final long minBalance;
        private boolean frozen;

        @SaulInit MutatesOnRejection(long initial, long minimum) {
            balance = initial;
            minBalance = minimum;
        }
        public void withdraw(long amount) {
            if (frozen) {
                balance -= 1;
                throw new IllegalStateException();
            }
            if (balance - minBalance < amount) throw new IllegalArgumentException();
            balance -= amount;
        }
        public void deposit(long amount) {}
        public void freeze() { frozen = true; }
    }

    @SaulContract(rejections = {
            @SaulContract.Rejection(action = "withdraw", exception = CustomRejection.class, reason = "insufficient_funds")
    })
    static final class CustomRejectionMapping {}

    static final class CustomRejection extends RuntimeException {
        CustomRejection() { throw new IllegalStateException(); }
    }

    static final class CustomRejectionAccount {
        private long balance;
        private long minBalance;
        private boolean frozen;
        @SaulInit CustomRejectionAccount(long balance, long minBalance) {
            this.balance = balance;
            this.minBalance = minBalance;
        }
        public void withdraw(long amount) { throw new CustomRejection(); }
        public void deposit(long amount) {}
        public void freeze() {}
    }

    static final class Empty {
        private boolean active;
        @SaulInit Empty() {}
        public void touch() {}
    }

    private static final String QUOTA = """
            machine Quota
              field remaining: Nat(0..2)
              init(initial: Nat(0..2))
              action consume()
              invariant :nonnegative do |q: Quota|
                q.remaining >= 0
              end
            end
            implement Quota
              def init(initial: Nat(0..2)) : StepResult(Quota)
                guard initial > 0, :empty
                StepResult.accepted(Quota.new(remaining: initial))
              end
              on consume() do
                guard self.remaining > 0, :empty
                self.with(remaining: self.remaining - 1)
              end
            end
            proof :nonnegative do
              init do |initial|
                qed
              end
              step do |q, act, ih|
                case act
                when QuotaAction.consume then qed
                end
              end
            end
            """;

    @SaulContract(rejections = {
            @SaulContract.Rejection(exception = IllegalArgumentException.class, reason = "empty"),
            @SaulContract.Rejection(action = "consume", exception = IllegalArgumentException.class, reason = "empty")
    })
    static final class QuotaMapping {}

    static final class Quota {
        private int remaining;
        @SaulInit Quota(int initial) {
            if (initial == 0) throw new IllegalArgumentException();
            remaining = initial;
        }
        public void consume() {
            if (remaining == 0) throw new IllegalArgumentException();
            remaining--;
        }
    }

    static final class BrokenConstructor {
        private int remaining;
        @SaulInit BrokenConstructor(int initial) { remaining = initial; }
        public void consume() {
            if (remaining == 0) throw new IllegalArgumentException();
            remaining--;
        }
    }

    static final class HiddenQuota {
        private int remaining;
        private final boolean initialized;
        @SaulInit HiddenQuota(int initial) {
            if (initial == 0) throw new IllegalArgumentException();
            remaining = initial;
            initialized = remaining > 0;
        }
        public void consume() {
            if (!initialized || remaining == 0) throw new IllegalArgumentException();
            remaining--;
        }
    }
}
