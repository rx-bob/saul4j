package dev.saul4j;

import dev.saul4j.generated.AccountAdapter;
import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import dev.saul4j.junit.SaulExtension;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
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
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class AccountE2ETest {
    private static final String LAWS = "contracts/Account.laws.saul";
    private static final String PROOF = "contracts/Account.proof.saul";

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42,
            requiredCoverage = "frozen_blocks_withdraw", rejections = {
                @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "ZERO", reason = "zero_deposit"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FUNDS", reason = "insufficient_funds")
            })
    @Nested
    class AccountBinding {
        private Class<? extends AccountService> type = AccountService.class;

        @SaulSubject
        AccountService subject(@SaulInit long initial, long min) throws Throwable {
            try {
                return type.getDeclaredConstructor(long.class, long.class).newInstance(initial, min);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                throw failure.getCause();
            }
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
        assertEquals(SaulViolation.StatusDirection.UNEXPECTED_REJECTION,
                error.getViolation().getStatusDirection().orElseThrow());
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
        assertEquals("exact withdrawal denied", error.getCause().getMessage());
        List<?> steps = failingSteps(error.getViolation());
        assertEquals(1, steps.size());
        assertTrue(steps.get(0).toString().contains("withdraw"));
    }

    @Test
    void shrinksFrozenAccountBugToTwoSteps() {
        SaulViolation violation = conformanceFailure(FrozenBug.class).getViolation();
        assertEquals(SaulViolation.StatusDirection.MISSING_REJECTION, violation.getStatusDirection().orElseThrow());
        List<?> steps = failingSteps(violation);
        assertEquals("withdraw", violation.getIdentity().getAction());
        assertEquals("step 2 (withdraw)", violation.getLocation());
        assertNotEquals(violation.getOriginalEvidence().getLocation(), violation.getLocation());
        assertTrue(((List<?>) violation.getOriginalTrace().get("steps")).size() > steps.size());
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).toString().contains("freeze"));
        assertTrue(steps.get(1).toString().contains("withdraw"));
    }

    @Test
    void exposesLegacyStatusOnlyRejections() throws IOException {
        SaulConformanceException error = assertThrows(SaulConformanceException.class,
                () -> verify(new MachineAdapter(AccountService.class), source(LAWS), source(PROOF)));
        assertEquals("reason_mismatch", error.getViolation().getKind());
        assertNull(error.getViolation().getActual());
    }

    @Test
    void distinguishesWrongReasonCrashAndRejectedWrite() {
        SaulConformanceException wrong = conformanceFailure(WrongReason.class);
        assertEquals("reason_mismatch", wrong.getViolation().getKind());
        assertTrue(wrong.getViolation().getIdentity().expectsRejectionReason("zero_deposit"));
        assertTrue(wrong.getViolation().getIdentity().observesRejectionReason("account_frozen"));
        assertEquals("zero_deposit", wrong.getViolation().getExpected());
        assertEquals("account_frozen", wrong.getViolation().getActual());

        SaulConformanceException crash = conformanceFailure(CrashOnDeposit.class);
        assertEquals("host_crash", crash.getViolation().getKind());
        assertInstanceOf(NullPointerException.class, crash.getCause());
        assertSame(crash.getCause(), crash.getViolation().getBestEvidence().getCause().orElseThrow());

        SaulConformanceException write = conformanceFailure(WriteOnReject.class);
        assertEquals("field_mismatch", write.getViolation().getKind());
        assertEquals(List.of("balance"), write.getViolation().getFieldPath());
        assertEquals((Long) write.getViolation().getExpected() + 1, write.getViolation().getActual());
        assertInstanceOf(AccountRejection.class, write.getCause());
    }

    @Test
    void mapsFalseAndEmptyReturnsToRejectionReasons() {
        String laws = String.join("\n",
                "machine Returns",
                "  field balance: Nat",
                "  init()",
                "  action try_false()",
                "  action try_empty()",
                "end", "");
        String proof = String.join("\n",
                "require \"LAWS\"",
                "implement Returns",
                "  def init() : StepResult(Returns)",
                "    StepResult.accepted(Returns.new(balance: 1))",
                "  end",
                "  on try_false() do",
                "    guard false, :declined",
                "    self",
                "  end",
                "  on try_empty() do",
                "    guard false, :empty",
                "    self",
                "  end",
                "end", "");
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(Returns.class))
                .verify("LAWS", bytes(laws), "PROOF", bytes(proof), "Returns", 42, 20, 10);
    }

    @Test
    void mapsFalseAndEmptyInitializationReturns() {
        String laws = String.join("\n",
                "machine Returns",
                "  field balance: Nat",
                "  init(accepted: Bool, use_false: Bool)",
                "  action noop()",
                "end", "");
        String proof = String.join("\n",
                "require \"LAWS\"",
                "implement Returns",
                "  def init(accepted: Bool, use_false: Bool) : StepResult(Returns)",
                "    if accepted",
                "      StepResult.accepted(Returns.new(balance: 1))",
                "    else",
                "      if use_false",
                "        StepResult.rejected(:declined)",
                "      else",
                "        StepResult.rejected(:empty)",
                "      end",
                "    end",
                "  end",
                "  on noop() do",
                "    self",
                "  end",
                "end", "");
        InitReturns fixture = new InitReturns();
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture))
                .verify("LAWS", bytes(laws), "PROOF", bytes(proof), "Returns", 42, 128, 1);
        assertTrue(fixture.declined > 0);
        assertTrue(fixture.empty > 0);
        assertTrue(fixture.accepted > 0);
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
    void generatedAccountReportsTheSameSwappedSnapshotAsTheAnnotationBinding() {
        SaulVerifier.verify(new GeneratedAccount(false));
        SaulViolation expected = conformanceFailure(SwappedBalance.class).getViolation();
        SaulViolation actual = SaulVerifier.assertViolation(new GeneratedAccount(true), expected.getIdentity()::equals);
        assertEquals(List.of("balance"), actual.getFieldPath());
        assertEquals(expected.getExpected(), actual.getExpected());
        assertEquals(expected.getActual(), actual.getActual());
        assertEquals(expected.getBestTrace(), actual.getBestTrace());
    }

    @Test
    void junitAndPublicVerificationReportTheSameViolation() {
        AccountBinding fixture = new AccountBinding();
        fixture.type = WrongBalance.class;
        SaulViolation direct = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(fixture)).getViolation();
        SaulViolation junit = assertThrows(SaulConformanceException.class,
                () -> new SaulExtension().beforeEach(extensionContext(fixture))).getViolation();
        assertEquals(direct.getKind(), junit.getKind());
        assertEquals(direct.getAction(), junit.getAction());
        assertEquals(direct.getFieldPath(), junit.getFieldPath());
        assertEquals(direct.getExpected(), junit.getExpected());
        assertEquals(direct.getActual(), junit.getActual());
        assertEquals(direct.getBestTrace(), junit.getBestTrace());
    }

    private ExtensionContext extensionContext(Object fixture) {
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
        return (ExtensionContext) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { ExtensionContext.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getRequiredTestClass" -> fixture.getClass();
                    case "getRequiredTestInstance" -> fixture;
                    case "getRoot" -> proxy;
                    case "getStore" -> store;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void explicitRunBudgetsAndCoverageAreInstanceLocal() {
        RequiredCoverage fixture = new RequiredCoverage(false);
        SaulVerifier.Run cleared = SaulVerifier.forMachine(fixture).traces(0).maxSteps(0).seed(17).requiredCoverage();
        assertTrue(cleared.verifyWithCoverage().requirementsMet());
        assertEquals(0, cleared.verifyWithCoverage().getSnapshots());
        assertThrows(SaulCoverageException.class, () -> SaulVerifier.forMachine(fixture).verify());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> cleared.traces(-1)).getMessage().contains("traces"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> cleared.maxSteps(-1)).getMessage().contains("maxSteps"));
    }

    @Test
    void overlappingRunsOnOneFixtureKeepIndependentSettings() throws Exception {
        AccountBinding fixture = new AccountBinding();
        SaulVerifier.Run quiet = SaulVerifier.forMachine(fixture).seed(17).traces(0).maxSteps(0).requiredCoverage();
        SaulVerifier.Run active = SaulVerifier.forMachine(fixture).seed(99).traces(15).maxSteps(6)
                .requiredCoverage("different_requirement");
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var quietReport = executor.submit(quiet::verifyWithCoverage);
            var activeFailure = executor.submit(() -> assertThrows(SaulCoverageException.class, active::verify));
            assertEquals(0, quietReport.get().getSnapshots());
            assertTrue(quietReport.get().getRequirements().isEmpty());
            SaulCoverageReport report = activeFailure.get().getReport();
            assertTrue(report.getSnapshots() > 0);
            assertEquals(List.of("different_requirement"),
                    report.getRequirements().stream().map(requirement -> requirement.get("name")).toList());
        }
    }

    @Test
    void builderAndAnnotationPreserveTheSameNegativeEvidence() {
        RequiredCoverage fixture = new RequiredCoverage(true);
        SaulViolation annotated = SaulVerifier.assertViolation(fixture,
                identity -> identity.getFieldPath().equals(List.of("balance")));
        SaulViolation configured = SaulVerifier.forMachine(fixture).assertViolation(
                identity -> identity.getFieldPath().equals(List.of("balance")));
        assertEquals(annotated.getIdentity(), configured.getIdentity());
        assertEquals(annotated.getOriginalTrace(), configured.getOriginalTrace());
        assertEquals(annotated.getBestTrace(), configured.getBestTrace());
    }

    @Test
    void listsOptionalTargetsAndSeparatesRequiredCoverageFromDivergence() {
        SaulCoverageReport complete = SaulVerifier.verifyWithCoverage(new AccountBinding());
        assertTrue(complete.requirementsMet());
        Map<String, Object> covered = complete.getRequirements().get(0);
        SaulCoverageReport.Target hit = complete.statusOf((String) covered.get("name"));
        assertEquals(SaulCoverageReport.Status.HIT, hit.getStatus());
        assertEquals(covered.get("count"), hit.getHitCount());
        assertTrue(hit.getHitCount() > 0);
        assertTrue(complete.getSnapshots() > 0);

        SaulCoverageReport optional = SaulVerifier.verifyWithCoverage(new OptionalCoverage(false));
        assertTrue(optional.requirementsMet());
        assertEquals(0, optional.getSnapshots());
        assertEquals(SaulCoverageReport.Status.UNHIT, optional.statusOf("frozen_blocks_withdraw").getStatus());
        assertEquals(0, optional.statusOf("frozen_blocks_withdraw").getHitCount());

        RequiredCoverage fixture = new RequiredCoverage(false);
        SaulCoverageException missing = assertThrows(SaulCoverageException.class,
                () -> new SaulExtension().beforeEach(extensionContext(fixture)));
        List<Map<String, Object>> requirements = missing.getReport().getRequirements();
        assertEquals("unhit", requirements.get(0).get("status"));
        assertEquals(0L, requirements.get(0).get("count"));
        assertEquals(LAWS, ((Map<?, ?>) requirements.get(0).get("span")).get("source"));
        SaulCoverageReport.Target unhit = missing.getReport().statusOf((String) requirements.get(0).get("name"));
        assertEquals(SaulCoverageReport.Status.UNHIT, unhit.getStatus());
        assertEquals(requirements.get(0).get("span"), unhit.getSourceSpan().orElseThrow());
        assertEquals("unknown", requirements.get(1).get("status"));
        assertEquals(SaulCoverageReport.Status.UNKNOWN,
                missing.getReport().statusOf((String) requirements.get(1).get("name")).getStatus());
        assertThrows(UnsupportedOperationException.class, () -> requirements.get(0).clear());

        SaulConformanceException divergence = assertThrows(SaulConformanceException.class,
                () -> SaulVerifier.verify(new RequiredCoverage(true)));
        assertEquals(List.of("balance"), divergence.getViolation().getFieldPath());
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 4, maxSteps = 0,
            rejections = @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"))
    static class OptionalCoverage {
        private final boolean faulty;

        OptionalCoverage(boolean faulty) { this.faulty = faulty; }

        @SaulSubject
        AccountService subject(long initial, long min) {
            return faulty ? new WrongBalance(initial, min) : new AccountService(initial, min);
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 4, maxSteps = 0,
            requiredCoverage = { "frozen_blocks_withdraw", "unknown_target" },
            rejections = @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"))
    static final class RequiredCoverage extends OptionalCoverage {
        RequiredCoverage(boolean faulty) { super(faulty); }
    }

    @Test
    void searchesAndReplaysDeterministicWitnesses(@TempDir Path temp) throws IOException {
        Path first = temp.resolve("account.json");
        Path second = temp.resolve("same-search.json");
        WitnessGate fixture = new WitnessGate();

        SaulCoverageException exhausted = assertThrows(SaulCoverageException.class,
                () -> SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(first, 1, 16, 8)));
        assertEquals(1L, ((Map<?, ?>) exhausted.getReport().getWitnessSearch().get("limits")).get("depth"));
        assertTrue((Long) exhausted.getReport().getWitnessSearch().get("explored_states") <= 16);
        assertFalse(Files.exists(first));

        SaulCoverageReport guided = SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(first, 2, 32, 8));
        SaulCoverageReport repeated = SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(second, 2, 32, 8));
        assertEquals(guided.getWitnessSearch(), repeated.getWitnessSearch());
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
        assertEquals("hit", guided.getRequirements().get(0).get("status"));
        assertEquals(0, guided.getSnapshots());
        assertTrue(guided.getTargets().stream().anyMatch(target ->
                target.get("name").equals("withdraw_conserves_value") && target.get("count").equals(1L)));

        SaulCoverageReport supplied = SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(first, 0, 0, 0));
        assertTrue(supplied.requirementsMet());
        assertTrue(supplied.getWitnessSearch().isEmpty());

        Files.writeString(second, "{\"version\":1,\"machine\":\"Account\",\"contract_id\":\"" + guided.getContractId()
                + "\",\"entries\":[{\"target\":\"frozen_blocks_withdraw\",\"init_args\":[0,0],\"steps\":[]}]}");
        SaulCoverageException missed = assertThrows(SaulCoverageException.class, () ->
                SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(second, 0, 0, 0)));
        assertTrue(missed.getReport().getWitnessDiagnostics().contains("Witness replay hit no coverage targets"));

        Path refreshed = temp.resolve("refreshed.json");
        Files.writeString(refreshed, Files.readString(second).replace("frozen_blocks_withdraw", "untouched_target"));
        SaulVerifier.verifyWithCoverage(fixture, new SaulWitnessOptions(refreshed, 2, 32, 8));
        assertTrue(Files.readString(refreshed).contains("untouched_target"));
        assertTrue(Files.readString(refreshed).contains("frozen_blocks_withdraw"));

        String changedLaws = source(LAWS) + "\n";
        ConformanceRunner runner = new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture));
        SaulCoverageReport regenerated = runner.verifyWithCoverage(LAWS, bytes(changedLaws), PROOF, bytes(source(PROOF)),
                "Account", 42, 0, 0, List.of("frozen_blocks_withdraw"), new SaulWitnessOptions(first, 2, 32, 8));
        assertNotEquals(guided.getContractId(), regenerated.getContractId());
        assertTrue(regenerated.getWitnessDiagnostics().get(0).contains("Stale witness"));
        assertTrue(Files.readString(first).contains(regenerated.getContractId()));
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 0, maxSteps = 0,
            requiredCoverage = "frozen_blocks_withdraw", rejections = {
                @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "ZERO", reason = "zero_deposit"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FUNDS", reason = "insufficient_funds")
            })
    static final class WitnessGate {
        @SaulSubject
        AccountService subject(long initial, long min) {
            return new AccountService(initial, min);
        }
    }

    @Test
    void carriesJavaCrashCause() {
        SaulConformanceException error = conformanceFailure(CrashOnRead.class);
        assertEquals("host_crash", error.getViolation().getKind());
        assertInstanceOf(UnsupportedOperationException.class, error.getCause());
        assertEquals("balance read failed", error.getCause().getMessage());
    }

    @Test
    void shrinksOnlyTheSelectedFieldFailure() {
        MultipleBugs fixture = new MultipleBugs();
        SaulViolation secondary = SaulVerifier.assertViolation(fixture,
                identity -> identity.getFieldPath().equals(List.of("min_balance")));
        assertEquals("Account", secondary.getIdentity().getMachine());
        assertEquals("init", secondary.getIdentity().getAction());
        assertEquals("field_mismatch", secondary.getIdentity().getKind());
        assertEquals("integer", secondary.getIdentity().getExpectedCategory());
        assertEquals("integer", secondary.getIdentity().getActualCategory());
        assertEquals(1L, initArgs(secondary.getBestTrace()).get(1));
        assertTrue(fixture.attempts.contains("crash"));
        assertTrue(fixture.attempts.contains("balance"));

        SaulViolation primary = SaulVerifier.assertViolation(new MultipleBugs(),
                identity -> identity.getFieldPath().equals(List.of("balance")));
        assertEquals("field_mismatch", primary.getKind());
        assertEquals(List.of("balance"), primary.getFieldPath());
        assertEquals(0L, initArgs(primary.getBestTrace()).get(1));
        assertNotEquals(secondary.getIdentity(), primary.getIdentity());
    }

    @Test
    void negativeAssertionFailsForSuccessOrOnlyADifferentViolation() {
        AssertionError success = assertThrows(AssertionError.class, () -> SaulVerifier.assertViolation(
                new AccountBinding(), identity -> identity.getFieldPath().equals(List.of("balance"))));
        assertTrue(success.getMessage().contains("every replay conformed"));
        AccountBinding fixture = new AccountBinding();
        fixture.type = WrongBalance.class;
        AssertionError different = assertThrows(AssertionError.class, () -> SaulVerifier.assertViolation(
                fixture, identity -> identity.getFieldPath().equals(List.of("frozen"))));
        SaulConformanceException observed = assertInstanceOf(SaulConformanceException.class, different.getCause());
        assertEquals(List.of("balance"), observed.getViolation().getFieldPath());
    }

    @Test
    void keepsTheFirstObservationOfTheSmallestWitness() {
        OneShotBalanceBug fixture = new OneShotBalanceBug();
        SaulViolation first = SaulVerifier.assertViolation(fixture,
                identity -> identity.getFieldPath().equals(List.of("balance")));
        assertNotEquals(first.getOriginalTrace(), first.getBestTrace());
        List<?> bestArgs = initArgs(first.getBestTrace());
        assertEquals(bestArgs.get(0), first.getExpected());
        assertEquals(((Long) bestArgs.get(0)) + 1, first.getActual());
        List<?> originalArgs = initArgs(first.getOriginalTrace());
        SaulViolation.Evidence original = first.getOriginalEvidence();
        assertEquals(originalArgs.get(0), original.getExpected());
        assertEquals(((Long) originalArgs.get(0)) + 1, original.getActual());
        assertNotEquals(original.getActual(), first.getActual());
        assertThrows(UnsupportedOperationException.class, original.getVerdict()::clear);
        assertTrue(fixture.seen.contains(bestArgs));
        assertEquals(bestArgs.get(0), fixture.subject((Long) bestArgs.get(0), (Long) bestArgs.get(1)).getBalance());
    }

    private static List<?> initArgs(Map<String, Object> trace) {
        return (List<?>) trace.get("init_args");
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
    void keepsAWitnessObservedBeforeLaterCleanupFailure() {
        ScopedFixture fixture = new ScopedFixture("init", count -> count == 3);
        SaulViolation violation = SaulVerifier.assertViolation(fixture,
                identity -> identity.getKind().equals("host_crash"));
        assertNotEquals(violation.getOriginalTrace(), violation.getBestTrace());
        assertEquals(0L, initArgs(violation.getBestTrace()).get(0));
        assertEquals("initialization failed", violation.getOriginalEvidence().getCause().orElseThrow().getMessage());
        assertEquals("cleanup failed", violation.getCleanupFailures().get(0).getMessage());
        assertEquals(3, fixture.events.size());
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

    private SaulConformanceException conformanceFailure(Class<? extends AccountService> type) {
        AccountBinding fixture = new AccountBinding();
        fixture.type = type;
        return assertThrows(SaulConformanceException.class, () -> SaulVerifier.verify(fixture));
    }

    private static List<?> failingSteps(SaulViolation violation) {
        return (List<?>) violation.getBestTrace().get("steps");
    }

    private void verify(Class<? extends AccountService> subject, String laws, String proof) {
        AccountBinding fixture = new AccountBinding();
        fixture.type = subject;
        verify(new MachineAdapter(fixture), laws, proof);
    }

    private static void verify(MachineAdapter adapter, String laws, String proof) {
        new ConformanceRunner(NativeLoader.load(), adapter)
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

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    static final class GeneratedAccount implements AccountAdapter<AccountService> {
        private final boolean swapSnapshot;

        GeneratedAccount(boolean swapSnapshot) {
            this.swapSnapshot = swapSnapshot;
        }

        @Override public SaulTransition<AccountService> initialize(InitArgs args, SaulReplayScope scope) {
            long initial = args.initial().longValueExact();
            long min = args.min().longValueExact();
            if (initial < min) return SaulTransition.rejected("below_minimum");
            return SaulTransition.accepted(new AccountService(initial, min));
        }

        @Override public SaulTransition<AccountService> deposit(AccountService subject, DepositArgs args) {
            if (subject.frozen) return SaulTransition.rejected("account_frozen");
            if (args.amount().signum() == 0) return SaulTransition.rejected("zero_deposit");
            subject.deposit(args.amount().longValueExact());
            return SaulTransition.accepted(subject);
        }

        @Override public SaulTransition<AccountService> withdraw(AccountService subject, WithdrawArgs args) {
            if (subject.frozen) return SaulTransition.rejected("account_frozen");
            long amount = args.amount().longValueExact();
            if (subject.balance - subject.minBalance < amount) return SaulTransition.rejected("insufficient_funds");
            subject.withdraw(amount);
            return SaulTransition.accepted(subject);
        }

        @Override public SaulTransition<AccountService> freeze(AccountService subject) {
            subject.freeze();
            return SaulTransition.accepted(subject);
        }

        @Override public Observation observe(AccountService subject) {
            return State.builder()
                    .balance(BigInteger.valueOf(swapSnapshot ? subject.minBalance : subject.balance))
                    .minBalance(BigInteger.valueOf(swapSnapshot ? subject.balance : subject.minBalance))
                    .frozen(subject.frozen)
                    .build();
        }
    }

    static final class SwappedBalance extends AccountService {
        SwappedBalance(long initial, long min) { super(initial, min); }
        @Override public long getBalance() { return minBalance; }
        @Override public long getMinBalance() { return balance; }
    }

    static class AccountService {
        protected long balance;
        protected final long minBalance;
        protected boolean frozen;

        @SaulInit
        AccountService(long initial, long min) {
            if (initial < min) throw new BelowMinimum();
            balance = initial;
            minBalance = min;
        }

        public long getBalance() { return balance; }
        public long getMinBalance() { return minBalance; }
        public boolean isFrozen() { return frozen; }

        public void deposit(long amount) {
            if (frozen) throw new AccountRejection("FROZEN");
            if (amount == 0) throw new AccountRejection("ZERO");
            balance += amount;
        }

        public void withdraw(long amount) {
            if (frozen) throw new AccountRejection("FROZEN");
            if (balance - minBalance < amount) throw new AccountRejection("FUNDS");
            balance -= amount;
        }

        public void freeze() { frozen = true; }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 10, maxSteps = 3, seed = 42,
            rejections = @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"))
    static final class MultipleBugs {
        final Set<String> attempts = new HashSet<>();

        @SaulSubject
        AccountService subject(long initial, long min) {
            if (initial == min && min > 0) {
                attempts.add("crash");
                throw new UnsupportedOperationException("cannot open account at minimum");
            }
            return new AccountService(initial, min) {
                @Override public long getBalance() {
                    if (min == 0) {
                        attempts.add("balance");
                        return super.getBalance() + 1;
                    }
                    return super.getBalance();
                }

                @Override public long getMinBalance() {
                    return min > 0 ? super.getMinBalance() + 1 : super.getMinBalance();
                }
            };
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 10, maxSteps = 0, seed = 42,
            rejections = @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"))
    static final class OneShotBalanceBug {
        final Set<List<Long>> seen = new HashSet<>();

        @SaulSubject
        AccountService subject(long initial, long min) {
            AccountService account = new AccountService(initial, min);
            if (seen.add(List.of(initial, min))) account.balance++;
            return account;
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 4, maxSteps = 20, seed = 42,
            rejections = {
                @SaulContract.Rejection(exception = BelowMinimum.class, reason = "below_minimum"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "ZERO", reason = "zero_deposit"),
                @SaulContract.Rejection(action = "deposit", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FROZEN", reason = "account_frozen"),
                @SaulContract.Rejection(action = "withdraw", exception = AccountRejection.class,
                        code = "FUNDS", reason = "insufficient_funds")
            })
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

    @SaulContract(rejections = {
        @SaulContract.Rejection(action = "try_false", reason = "declined",
                source = SaulContract.RejectionSource.FALSE_RETURN),
        @SaulContract.Rejection(action = "try_empty", reason = "empty",
                source = SaulContract.RejectionSource.EMPTY_RETURN)
    })
    public static final class Returns {
        public long getBalance() { return 1; }

        public void noop() {}

        @SaulAction(value = "try_false", rejectOnFalse = true)
        public boolean tryFalse() { return false; }

        @SaulAction(value = "try_empty", rejectOnEmpty = true)
        public java.util.Optional<Returns> tryEmpty() { return java.util.Optional.empty(); }
    }

    @SaulContract(rejections = {
        @SaulContract.Rejection(reason = "declined", source = SaulContract.RejectionSource.FALSE_RETURN),
        @SaulContract.Rejection(reason = "empty", source = SaulContract.RejectionSource.EMPTY_RETURN)
    })
    static final class InitReturns {
        int declined;
        int empty;
        int accepted;

        @SaulSubject(subjectType = Returns.class)
        Object initialize(boolean accept, boolean useFalse) {
            if (accept) {
                accepted++;
                return java.util.Optional.of(new Returns());
            }
            if (useFalse) {
                declined++;
                return false;
            }
            empty++;
            return java.util.Optional.empty();
        }
    }

    static final class BelowMinimum extends IllegalArgumentException {
        BelowMinimum() { super("Opening balance does not meet the minimum"); }
    }

    static final class AccountRejection extends IllegalArgumentException implements SaulRejectionCode {
        private final String code;

        AccountRejection(String code) {
            super("Account operation denied");
            this.code = code;
        }

        @Override public String rejectionCode() { return code; }
    }

    static final class WrongReason extends AccountService {
        WrongReason(long initial, long min) { super(initial, min); }

        @Override public void deposit(long amount) {
            if (!frozen && amount == 0) throw new AccountRejection("FROZEN");
            super.deposit(amount);
        }
    }

    static final class CrashOnDeposit extends AccountService {
        CrashOnDeposit(long initial, long min) { super(initial, min); }

        @Override public void deposit(long amount) {
            if (!frozen && amount == 0) throw new NullPointerException("deposit bug");
            super.deposit(amount);
        }
    }

    static final class WriteOnReject extends AccountService {
        WriteOnReject(long initial, long min) { super(initial, min); }

        @Override public void deposit(long amount) {
            if (!frozen && amount == 0) balance++;
            super.deposit(amount);
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class BoundaryBug extends AccountService {
        @SaulInit
        BoundaryBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (!frozen && balance - minBalance == amount) throw new IllegalArgumentException("exact withdrawal denied");
            super.withdraw(amount);
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Account", traces = 100, maxSteps = 20, seed = 42)
    @SaulSubject
    static final class FrozenBug extends AccountService {
        @SaulInit
        FrozenBug(long initial, long min) { super(initial, min); }

        @Override public void withdraw(long amount) {
            if (balance - minBalance < amount) throw new AccountRejection("FUNDS");
            balance -= amount;
        }
    }
}
