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

final class ProviderQuotaRouterEffectsTest {
    private static final String LAWS = """
            machine Provider
              field reads: Nat
              world ttl: Nat
              world other: Nat
              init()
              action query()
              action query_rejected()
              env action advance_day()
              env action fill_account()
              env action external_query(account: Nat, topic: Nat)
              effect provider_query(account: Nat, topic: Nat): Result(Nat, Symbol)
            end
            """;

    private static final String PROOF = """
            require "LAWS"
            implement Provider
              def init() : StepResult(Provider)
                StepResult.accepted(Provider.new(reads: 0))
              end
              on query() do
                self.with(reads: self.reads + 1)
              end
              on query_rejected() do
                reject :declined
              end
            end
            implement ProviderWorld
              def init() : StepResult(ProviderWorld)
                StepResult.accepted(ProviderWorld.new(ttl: 7, other: 0))
              end
              on advance_day() do
                self.with(ttl: self.ttl - 1)
              end
              on fill_account() do
                self.with(other: 1)
              end
              on external_query(account: Nat, topic: Nat) do
                self.provider_query(account, topic).world
              end
              def provider_query(self, account: Nat, topic: Nat) : ProviderWorld_provider_query_Effect
                if account != 1 or topic != 1 then
                  ProviderWorld_provider_query_Effect.new(world: self, result: Result.err(:unknown_topic))
                elsif self.ttl > 0 then
                  ProviderWorld_provider_query_Effect.new(world: self, result: Result.ok(0))
                elsif self.other >= 1 then
                  ProviderWorld_provider_query_Effect.new(world: self, result: Result.err(:quota_exceeded))
                else
                  ProviderWorld_provider_query_Effect.new(world: self.with(ttl: 7), result: Result.ok(1))
                end
              end
            end
            """;

    @Test
    void stubReceivesSequentialWorldRepliesIncludingQuotaExhaustion() {
        Fixture fixture = new Fixture();
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture)).verify(
                "LAWS", LAWS.getBytes(StandardCharsets.UTF_8), "PROOF",
                PROOF.getBytes(StandardCharsets.UTF_8), "Provider", 42, 30, 55);
        assertTrue(fixture.sawCharge);
        assertTrue(fixture.sawQuota);
        assertTrue(fixture.sawRejectedQueryWithCharge);
    }

    @Test
    void skippingARequiredZeroCostQueryFailsWithUnchangedWorldAndMatchingState() {
        String laws = LAWS.replace("  action query()", "  action query()\n  monitor query requires provider_query");
        String proof = PROOF.replace("  on query() do",
                "  on query() do\n    expect provider_query(1, 1)\n    expect provider_query(1, 1)");
        Fixture correct = new Fixture();
        verify(correct, laws, proof);

        Fixture missing = new Fixture();
        missing.skipQuery = true;
        SaulConformanceException error = assertThrows(
                SaulConformanceException.class, () -> verify(missing, laws, proof));
        assertEquals("effect_missing", error.getViolation().getKind());
        assertEquals(List.of("effects", "provider_query"), error.getViolation().getFieldPath());
        assertEquals(List.of(1L, 1L), error.getViolation().getExpected());
        assertEquals(Boolean.TRUE, missing.firstSkippedQueryWasActive);
    }

    private static void verify(Fixture fixture, String laws, String proof) {
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture)).verify(
                "LAWS", laws.getBytes(StandardCharsets.UTF_8), "PROOF",
                proof.getBytes(StandardCharsets.UTF_8), "Provider", 42, 30, 55);
    }

    @SaulContract(rejections = {
        @SaulContract.Rejection(action = "query_rejected", exception = Declined.class, reason = "declined")
    }, laws = "", machine = "Provider")
    static final class Fixture {
        boolean sawCharge;
        boolean sawQuota;
        boolean sawRejectedQueryWithCharge;
        boolean skipQuery;
        Boolean firstSkippedQueryWasActive;

        @SaulSubject
        public Subject subject(SaulReplayScope scope) {
            return new Subject(this, new Stub(scope.effects()), scope.world());
        }
    }

    static final class Subject {
        private final Fixture fixture;
        private final Stub stub;
        private final SaulWorldView world;
        private long reads;

        Subject(Fixture fixture, Stub stub, SaulWorldView world) {
            this.fixture = fixture;
            this.stub = stub;
            this.world = world;
        }

        @SaulAction("query")
        public void query() {
            if (fixture.skipQuery) {
                if (fixture.firstSkippedQueryWasActive == null) {
                    fixture.firstSkippedQueryWasActive = (Long) world.read("ttl") > 0;
                }
            } else {
                queryTwice();
            }
            reads++;
        }

        @SaulAction("query_rejected")
        public void queryRejected() {
            if (queryTwice()) fixture.sawRejectedQueryWithCharge = true;
            throw new Declined();
        }

        private boolean queryTwice() {
            Map<?, ?> first = stub.query(1L, 1L);
            Map<?, ?> second = stub.query(1L, 1L);
            if ("err".equals(first.get("$variant"))) {
                assertEquals(Map.of("$sym", "quota_exceeded"), ((List<?>) first.get("$args")).get(0));
                assertEquals(first, second);
                fixture.sawQuota = true;
                return false;
            }
            assertEquals("ok", first.get("$variant"));
            assertEquals(Map.of("$variant", "ok", "$args", List.of(0L)), second);
            boolean charged = List.of(1L).equals(first.get("$args"));
            if (charged) {
                fixture.sawCharge = true;
                assertEquals(7L, world.read("ttl"));
            } else {
                assertEquals(List.of(0L), first.get("$args"));
            }
            return charged;
        }

        @SaulField("reads")
        public long reads() {
            return reads;
        }
    }

    static final class Declined extends IllegalStateException {}

    private static final class Stub {
        private final SaulWorldEffects effects;

        Stub(SaulWorldEffects effects) {
            this.effects = effects;
        }

        Map<?, ?> query(long account, long topic) {
            return (Map<?, ?>) effects.call("provider_query", account, topic);
        }
    }
}
