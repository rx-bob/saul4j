package dev.saul4j;

import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FiniteChoiceReplayTest {
    private static final String LAWS = """
            machine Choice
              field primary: Nat
              field reverse: Nat
              world owned: Bool
              init()
              action route()
              action check(amount: Nat)
              monitor route requires query
              effect query(account: Nat): Bool
            end
            """;

    private static final String PROOF = """
            require "LAWS"
            implement Choice
              def init() : StepResult(Choice)
                StepResult.accepted(Choice.new(primary: 0, reverse: 0))
              end
              on route() do
                choose
                  expect query(1)
                  self.with(primary: 1, reverse: 1)
                or
                  expect query(2)
                  self.with(primary: 2, reverse: 2)
                end
              end
              on check(amount: Nat) do
                self
              end
            end
            implement ChoiceWorld
              def init() : StepResult(ChoiceWorld)
                StepResult.accepted(ChoiceWorld.new(owned: true))
              end
              def query(self, account: Nat) : ChoiceWorld_query_Effect
                ChoiceWorld_query_Effect.new(world: self, result: self.owned)
              end
            end
            """;

    @Test
    void eitherObservedChoiceSuppliesTheNextStep() {
        Fixture fixture = new Fixture(Mode.BOTH);
        verify(fixture);
        assertTrue(fixture.routesA > 0);
        assertTrue(fixture.routesB > 0);
        assertTrue(fixture.checkedAfterA > 0);
        assertTrue(fixture.checkedAfterB > 0);
    }

    @Test
    void queryAAndBothStoresBFailAsOneObservation() {
        Fixture fixture = new Fixture(Mode.MIXED);
        SaulViolation violation = assertThrows(SaulConformanceException.class, () -> verify(fixture)).getViolation();
        Map<String, Object> verdict = violation.getOriginalEvidence().getVerdict();
        assertEquals("field_mismatch", verdict.get("kind"));
        assertEquals(List.of("primary"), verdict.get("field_path"));
        List<?> effects = (List<?>) verdict.get("effects");
        assertEquals(List.of(1L), ((Map<?, ?>) effects.get(0)).get("args"));
        assertEquals(1, ((List<?>) verdict.get("choice_paths")).size());
        assertTrue(((List<?>) violation.getOriginalTrace().get("observations")).size() > 0);
    }

    @Test
    void shrinkingPreservesTheObservedBranchForTheSameFieldFailure() {
        Fixture fixture = new Fixture(Mode.B_THEN_A_OTHER_FAULT);
        SaulViolation violation = new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture)).assertViolation(
                "LAWS", LAWS.getBytes(StandardCharsets.UTF_8), "PROOF", PROOF.getBytes(StandardCharsets.UTF_8),
                "Choice", 42, 16, 40,
                failure -> failure.isKind(SaulViolation.Kind.FIELD_MISMATCH) && "check".equals(failure.getAction()),
                null);
        assertEquals("check", violation.getAction());
        assertEquals(SaulViolation.Category.INTEGER, violation.getIdentity().getExpectedCategoryType());
        assertEquals(SaulViolation.Category.INTEGER, violation.getIdentity().getActualCategoryType());
        assertEquals(List.of("reverse"), violation.getFieldPath());
        assertEquals(2L, violation.getExpected());
        assertEquals(99L, violation.getActual());
        assertTrue(fixture.routesA > 0, "shrink replay must take branch A");
        assertTrue(fixture.checkedAfterA > 0, "shrink replay must exercise the similar branch A fault");
        assertEquals(violation.getOriginalTrace(), violation.getBestTrace());
        assertEquals(violation.getOriginalEvidence().getChoices(), violation.getBestEvidence().getChoices());
        assertTrue(violation.getBestEvidence().getChoices().containsKey("route"));
    }

    private static void verify(Fixture fixture) {
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture)).verify(
                "LAWS", LAWS.getBytes(StandardCharsets.UTF_8), "PROOF",
                PROOF.getBytes(StandardCharsets.UTF_8), "Choice", 42, 16, 40);
    }

    private enum Mode { BOTH, MIXED, B_THEN_A_OTHER_FAULT }

    static final class Fixture {
        final Mode mode;
        int subjects;
        int routesA;
        int routesB;
        int checkedAfterA;
        int checkedAfterB;

        Fixture(Mode mode) {
            this.mode = mode;
        }

        @SaulSubject
        public Subject subject(SaulReplayScope scope) {
            boolean chooseB = mode == Mode.B_THEN_A_OTHER_FAULT ? subjects == 0 : subjects % 2 == 1;
            subjects++;
            return new Subject(this, scope.effects(), chooseB);
        }
    }

    static final class Subject {
        private final Fixture fixture;
        private final SaulWorldEffects provider;
        private final boolean chooseB;
        private long primary;
        private long reverse;

        Subject(Fixture fixture, SaulWorldEffects provider, boolean chooseB) {
            this.fixture = fixture;
            this.provider = provider;
            this.chooseB = chooseB;
        }

        @SaulAction("route")
        public void route() {
            long account = chooseB ? 2 : 1;
            if (fixture.mode == Mode.MIXED) account = 1;
            assertEquals(true, provider.call("query", account));
            if (account == 1) fixture.routesA++;
            if (account == 2) fixture.routesB++;
            primary = reverse = fixture.mode == Mode.MIXED ? 2 : account;
        }

        @SaulAction("check")
        public void check(long amount) {
            if (primary == 1) fixture.checkedAfterA++;
            if (primary == 2) fixture.checkedAfterB++;
            if (fixture.mode == Mode.B_THEN_A_OTHER_FAULT && primary > 0) reverse = primary == 2 ? 99 : 98;
        }

        @SaulField("primary")
        public long primary() {
            return primary;
        }

        @SaulField("reverse")
        public long reverse() {
            return reverse;
        }
    }
}
