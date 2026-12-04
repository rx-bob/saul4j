package dev.saul4j;

import dev.saul4j.generated.BoundedQuotaAdapter;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BoundedQuotaAdapterTest {
    @Test
    void generatedAdapterAcceptsCapacityLimitAndExecutesRawOverLimitAction() {
        Quota fixture = new Quota(false);
        SaulVerifier.verify(fixture);
        assertTrue(fixture.acceptedRaw.contains(BigInteger.valueOf(30)));
        assertTrue(fixture.rejectedRaw.contains(BigInteger.valueOf(31)));
    }

    @Test
    void nativeReplayReportsAnOutOfRangeSnapshot() {
        SaulVerificationException error = assertThrows(SaulVerificationException.class,
                () -> SaulVerifier.verify(new Quota(true)));
        assertTrue(error.getMessage().contains("NumericOutOfBounds"), error.getMessage());
    }

    @Test
    void generatedInputDecoderChecksSignedAndNaturalDomains() throws Throwable {
        Quota fixture = new Quota(false);
        try (SaulReplayScope scope = new SaulReplayScope()) {
            fixture.invokeInit(List.of(30, 2, -3, -8, 7), scope);
            fixture.invokeInit(List.of(0, 7, 4, -2, 7), scope);
            assertThrows(IllegalArgumentException.class, () -> fixture.invokeInit(List.of(31, 2, -3, -8, 7), scope));
            assertThrows(IllegalArgumentException.class, () -> fixture.invokeInit(List.of(0, 1, -3, -8, 7), scope));
            assertThrows(IllegalArgumentException.class, () -> fixture.invokeInit(List.of(0, 7, 5, -2, 7), scope));
            assertThrows(IllegalArgumentException.class, () -> fixture.invokeInit(List.of(0, 7, 4, -1, 7), scope));
        }
    }

    @Test
    void compactAdapterKeepsWireValuesAndDistinguishesZeroFromMissing() throws Throwable {
        Quota standard = new Quota(false);
        CompactQuota compact = new CompactQuota(false);
        try (SaulReplayScope scope = new SaulReplayScope()) {
            List<?> wire = List.of(0, 7, -3, -8, 7);
            assertEquals(standard.snapshot(standard.invokeInit(wire, scope).getSubject()),
                    compact.snapshot(compact.invokeInit(wire, scope).getSubject()));
            assertThrows(IllegalArgumentException.class, () -> compact.invokeInit(List.of(0, 8, -3, -8, 7), scope));
            assertThrows(IllegalArgumentException.class, () -> compact.invokeInit(
                    List.of(BigInteger.ONE.shiftLeft(64), 7, -3, -8, 7), scope));
        }
        NullPointerException missing = assertThrows(NullPointerException.class,
                () -> CompactQuota.InitArgs.builder().window(7).credit(-3).debt(-8).singleton(7).build());
        assertEquals("capacity", missing.getMessage());
        CompactQuota.InitArgs zero = CompactQuota.InitArgs.builder()
                .capacity(0).window(7).credit(-3).debt(-8).singleton(7).build();
        assertEquals(0, zero.capacity());
    }

    @Test
    void compactReplayKeepsRawCapacityAndNativeObservationDiagnostics() {
        CompactQuota compact = new CompactQuota(false);
        SaulVerifier.verify(compact);
        assertTrue(compact.delegate.acceptedRaw.contains(BigInteger.valueOf(30)));
        assertTrue(compact.delegate.rejectedRaw.contains(BigInteger.valueOf(31)));
        SaulVerificationException error = assertThrows(SaulVerificationException.class,
                () -> SaulVerifier.verify(new CompactQuota(true)));
        assertTrue(error.getMessage().contains("NumericOutOfBounds"), error.getMessage());
    }

    @SaulContract(laws = "contracts/BoundedQuota.laws.saul", proof = "contracts/BoundedQuota.proof.saul",
            machine = "BoundedQuota", traces = 128, maxSteps = 15, seed = 42)
    static final class CompactQuota implements dev.saul4j.generated.compact.BoundedQuotaAdapter<Account> {
        final Quota delegate;

        CompactQuota(boolean invalidObservation) {
            this.delegate = new Quota(invalidObservation);
        }

        @Override public SaulTransition<Account> initialize(InitArgs args, SaulReplayScope scope) {
            return delegate.initialize(Quota.InitArgs.builder()
                    .capacity(BigInteger.valueOf(args.capacity())).window(BigInteger.valueOf(args.window()))
                    .credit(BigInteger.valueOf(args.credit())).debt(BigInteger.valueOf(args.debt()))
                    .singleton(BigInteger.valueOf(args.singleton())).build(), scope);
        }

        @Override public SaulTransition<Account> setCapacity(Account subject, SetCapacityArgs args) {
            return delegate.setCapacity(subject, Quota.SetCapacityArgs.builder().raw(args.raw()).build());
        }

        @Override public SaulTransition<Account> increase(Account subject) {
            return delegate.increase(subject);
        }

        @Override public SaulTransition<Account> tick(Account subject) {
            return delegate.tick(subject);
        }

        @Override public SaulTransition<Account> setOffsets(Account subject, SetOffsetsArgs args) {
            return delegate.setOffsets(subject, Quota.SetOffsetsArgs.builder()
                    .credit(BigInteger.valueOf(args.credit())).debt(BigInteger.valueOf(args.debt())).build());
        }

        @Override public Observation observe(Account subject) {
            Quota.Observation observed = delegate.observe(subject);
            return State.builder().capacity(observed.capacity().intValueExact())
                    .ttl(observed.ttl().intValueExact()).window(observed.window().intValueExact())
                    .credit(observed.credit().intValueExact()).debt(observed.debt().intValueExact())
                    .singleton(observed.singleton().intValueExact()).build();
        }
    }

    @SaulContract(laws = "contracts/BoundedQuota.laws.saul", proof = "contracts/BoundedQuota.proof.saul",
            machine = "BoundedQuota", traces = 128, maxSteps = 15, seed = 42)
    static final class Quota implements BoundedQuotaAdapter<Account> {
        final boolean invalidObservation;
        final List<BigInteger> acceptedRaw = new ArrayList<>();
        final List<BigInteger> rejectedRaw = new ArrayList<>();

        Quota(boolean invalidObservation) {
            this.invalidObservation = invalidObservation;
        }

        @Override public SaulTransition<Account> initialize(InitArgs args, SaulReplayScope scope) {
            Account account = new Account();
            account.capacity = args.capacity();
            account.window = args.window();
            account.ttl = args.window();
            account.credit = args.credit();
            account.debt = args.debt();
            account.singleton = args.singleton();
            return SaulTransition.accepted(account);
        }

        @Override public SaulTransition<Account> setCapacity(Account subject, SetCapacityArgs args) {
            if (args.raw().compareTo(BigInteger.valueOf(30)) > 0) {
                rejectedRaw.add(args.raw());
                return SaulTransition.rejected("capacity_out_of_range");
            }
            acceptedRaw.add(args.raw());
            subject.capacity = args.raw();
            return SaulTransition.accepted(subject);
        }

        @Override public SaulTransition<Account> increase(Account subject) {
            if (subject.capacity.compareTo(BigInteger.valueOf(30)) >= 0) {
                return SaulTransition.rejected("capacity_out_of_range");
            }
            subject.capacity = subject.capacity.add(BigInteger.ONE);
            return SaulTransition.accepted(subject);
        }

        @Override public SaulTransition<Account> tick(Account subject) {
            if (subject.ttl.signum() == 0) return SaulTransition.rejected("expired");
            subject.ttl = subject.ttl.subtract(BigInteger.ONE);
            return SaulTransition.accepted(subject);
        }

        @Override public SaulTransition<Account> setOffsets(Account subject, SetOffsetsArgs args) {
            subject.credit = args.credit();
            subject.debt = args.debt();
            return SaulTransition.accepted(subject);
        }

        @Override public Observation observe(Account subject) {
            return State.builder().capacity(invalidObservation ? BigInteger.valueOf(31) : subject.capacity)
                    .ttl(subject.ttl).window(subject.window).credit(subject.credit).debt(subject.debt)
                    .singleton(subject.singleton).build();
        }
    }

    static final class Account {
        BigInteger capacity;
        BigInteger ttl;
        BigInteger window;
        BigInteger credit;
        BigInteger debt;
        BigInteger singleton;
    }
}
