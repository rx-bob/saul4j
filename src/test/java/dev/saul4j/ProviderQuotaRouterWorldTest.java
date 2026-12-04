package dev.saul4j;

import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.NativeLoader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProviderQuotaRouterWorldTest {
    private static final String LAWS = """
            machine Router
              field reads: Nat
              world ttl: Nat
              world owned: Bool
              init()
              action probe()
              env action advance_day()
              env action revoke()
            end
            """;

    private static final String PROOF = """
            require "LAWS"
            implement Router
              def init() : StepResult(Router)
                StepResult.accepted(Router.new(reads: 0))
              end
              on probe() do
                self.with(reads: self.reads + 1)
              end
            end
            implement RouterWorld
              def init() : StepResult(RouterWorld)
                StepResult.accepted(RouterWorld.new(ttl: 7, owned: true))
              end
              on advance_day() do
                self.with(ttl: self.ttl - 1)
              end
              on revoke() do
                self.with(owned: false)
              end
            end
            """;

    @Test
    void providerStubReadsDaySixDaySevenAndRevocationFromItsReplay() {
        Fixture fixture = new Fixture(false);
        verify(fixture);
        assertTrue(fixture.sawExpiryAfterDaySix);
        assertTrue(fixture.sawRevoked);
        assertTrue(fixture.subjects > 1);
        assertThrows(IllegalStateException.class, () -> fixture.lastView.read("ttl"));
    }

    @Test
    void shrinkAttemptsStartWithFreshWorldAndSubject() {
        Fixture fixture = new Fixture(true);
        SaulConformanceException error = assertThrows(SaulConformanceException.class, () -> verify(fixture));
        assertEquals("field_mismatch", error.getViolation().getKind());
        assertTrue(fixture.subjectsAfterFirstFault > 0);
    }

    private static void verify(Fixture fixture) {
        new ConformanceRunner(NativeLoader.load(), new MachineAdapter(fixture)).verify(
                "LAWS", LAWS.getBytes(StandardCharsets.UTF_8), "PROOF",
                PROOF.getBytes(StandardCharsets.UTF_8), "Router", 42, 24, 48);
    }

    static final class Fixture {
        final boolean injectFault;
        int subjects;
        int subjectsAfterFirstFault;
        boolean faultReached;
        boolean sawExpiryAfterDaySix;
        boolean sawRevoked;
        SaulWorldView lastView;

        Fixture(boolean injectFault) {
            this.injectFault = injectFault;
        }

        @SaulSubject
        public Router subject(SaulReplayScope scope) {
            SaulWorldView world = scope.world();
            assertEquals(7L, world.read("ttl"));
            assertEquals(true, world.read("owned"));
            lastView = world;
            subjects++;
            if (faultReached) subjectsAfterFirstFault++;
            return new Router(this, new Provider(world));
        }
    }

    static final class Router {
        private final Fixture fixture;
        private final Provider provider;
        private long reads;
        private boolean sawDaySix;

        Router(Fixture fixture, Provider provider) {
            this.fixture = fixture;
            this.provider = provider;
        }

        @SaulAction("probe")
        public void probe() {
            long ttl = provider.remainingDays();
            if (ttl == 1) sawDaySix = true;
            if (ttl == 0 && sawDaySix) fixture.sawExpiryAfterDaySix = true;
            if (!provider.owned()) fixture.sawRevoked = true;
            reads++;
            if (fixture.injectFault && ttl == 0) {
                fixture.faultReached = true;
                reads++;
            }
        }

        @SaulField("reads")
        public long reads() {
            return reads;
        }
    }

    private static final class Provider {
        private final SaulWorldView world;

        Provider(SaulWorldView world) {
            this.world = world;
        }

        long remainingDays() {
            return (Long) world.read("ttl");
        }

        boolean owned() {
            return (Boolean) world.read("owned");
        }
    }
}
