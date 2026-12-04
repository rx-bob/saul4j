package dev.saul4j;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.MachineAdapter;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Dependency-free executable checks; run with assertions enabled or via main. */
public final class MachineAdapterTest {
    @Test
    public void codecAndMachineBindingContracts() throws Throwable {
        jsonRoundTripsWireValues();
        bindsMutableAndImmutableServices();
        mapsOnlyConfiguredDomainErrorsToRejection();
        bindsAnnotatedFixtureFactory();
        bindsRecordAndBooleanAction();
    }

    @Test
    void diagnosesAmbiguousRejectionRules() {
        IllegalArgumentException error = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> new MachineAdapter(new AmbiguousFixture()));
        check(error.getMessage().contains("Ambiguous Saul rejection mapping for action 'withdraw'"),
                "overlapping exception rules name their operation");
    }

    public static void main(String[] args) throws Throwable {
        jsonRoundTripsWireValues();
        bindsMutableAndImmutableServices();
        mapsOnlyConfiguredDomainErrorsToRejection();
        bindsAnnotatedFixtureFactory();
        bindsRecordAndBooleanAction();
    }

    private static void jsonRoundTripsWireValues() {
        String input = "{\"z\":-9223372036854775808,\"sym\":{\"$sym\":\"frozen\"}," +
                "\"adt\":{\"$variant\":\"some\",\"$args\":[18446744073709551615]}," +
                "\"text\":\"quote \\\" slash \\\\ line\\n\"}";
        Object parsed = JsonCodec.parse(input.getBytes(StandardCharsets.UTF_8));
        String canonical = JsonCodec.writeString(parsed);
        check(canonical.startsWith("{\"adt\":"), "object keys should serialize canonically");
        Object reparsed = JsonCodec.parse(canonical.getBytes(StandardCharsets.UTF_8));
        Map<?, ?> map = (Map<?, ?>) reparsed;
        Map<?, ?> adt = (Map<?, ?>) map.get("adt");
        Object unsigned = ((java.util.List<?>) adt.get("$args")).get(0);
        check(unsigned instanceof BigInteger && unsigned.equals(new BigInteger("18446744073709551615")), "u64 must remain lossless");
        check(Long.valueOf(Long.MIN_VALUE).equals(map.get("z")), "i64 minimum must remain lossless");
        expectJsonError("[01]");
        expectJsonError("{\"a\":1,\"a\":2}");
        String text = "é 🌱";
        check(text.equals(JsonCodec.parse(JsonCodec.write(text))), "non-ASCII UTF-8 round trip");
        try {
            JsonCodec.parse(new byte[]{'"', (byte) 0xed, (byte) 0xa0, (byte) 0x80, '"'});
            throw new AssertionError("UTF-8 must reject directly encoded surrogates");
        } catch (JsonCodec.JsonException expected) {
            check(expected.getOffset() == 4, "syntax errors report byte offsets");
        }
    }

    private static void bindsMutableAndImmutableServices() throws Throwable {
        MachineAdapter mutable = new MachineAdapter(MutableAccount.class);
        MachineAdapter.StepResult initial = mutable.initialize(Arrays.<Object>asList(100L, 20L));
        check(initial.isAccepted(), "mutable init accepted");
        Object account = initial.getState();
        MachineAdapter.StepResult deposit = mutable.step(account, "deposit", Collections.<Object>singletonList(25L));
        check(deposit.isAccepted() && deposit.getState() == account, "void action keeps mutable subject");
        Map<String, Object> state = mutable.state(account, Arrays.asList("balance", "min_balance", "frozen"));
        check(Long.valueOf(125).equals(state.get("balance")), "balance getter");
        check(Long.valueOf(20).equals(state.get("min_balance")), "snake-case getter mapping");
        check(Boolean.FALSE.equals(state.get("frozen")), "boolean getter");

        MachineAdapter immutable = new MachineAdapter(ImmutableAccount.class);
        Object before = immutable.initialize(Arrays.<Object>asList(9L)).getState();
        MachineAdapter.StepResult changed = immutable.step(before, "credit", Collections.<Object>singletonList(3L));
        check(changed.isAccepted() && changed.getState() != before, "immutable action replaces subject");
        check(Long.valueOf(12).equals(immutable.state(changed.getState(), Collections.singleton("balance")).get("balance")), "immutable state extracted");
    }

    private static void mapsOnlyConfiguredDomainErrorsToRejection() throws Throwable {
        MachineAdapter adapter = new MachineAdapter(MutableAccount.class);
        Object account = adapter.initialize(Arrays.<Object>asList(10L, 0L)).getState();
        MachineAdapter.StepResult rejected = adapter.step(account, "withdraw", Collections.<Object>singletonList(11L));
        check(!rejected.isAccepted() && "insufficient_funds".equals(rejected.getReason()), "domain rejection maps cleanly");
        try {
            adapter.step(account, "withdraw", Collections.<Object>singletonList("not a number"));
            throw new AssertionError("binding errors must propagate");
        } catch (IllegalArgumentException expected) { check(!"not a number".equals(expected.getMessage()), "conversion failure is not a domain rejection"); }
        try {
            adapter.step(account, "explode", Collections.emptyList());
            throw new AssertionError("unexpected exception should propagate");
        } catch (ArithmeticException expected) { /* unexpected bugs remain visible */ }
    }

    private static void bindsAnnotatedFixtureFactory() throws Throwable {
        Fixture fixture = new Fixture();
        MachineAdapter adapter = new MachineAdapter(fixture);
        Object subject = adapter.initialize(Arrays.<Object>asList(7L, 2L)).getState();
        check(Long.valueOf(7).equals(adapter.state(subject, Collections.singleton("balance")).get("balance")), "fixture factory bound to test instance");
        MachineAdapter.StepResult rejected = adapter.step(subject, "customReject", Collections.emptyList());
        check(!rejected.isAccepted() && "fixture_rejection".equals(rejected.getReason()), "contract rejection config sourced from fixture");
    }

    private static void bindsRecordAndBooleanAction() throws Throwable {
        MachineAdapter adapter = new MachineAdapter(RecordAccount.class);
        Object record = adapter.initialize(Arrays.<Object>asList(10L, 2L)).getState();
        check(Long.valueOf(2).equals(adapter.state(record, Collections.singleton("min_balance")).get("min_balance")),
                "record accessor maps snake_case");
        MachineAdapter.StepResult accepted = adapter.step(record, "confirm",
                Collections.singletonList(Collections.singletonMap("$sym", "allowed")));
        check(accepted.isAccepted() && accepted.getState() == record, "true result keeps the subject");
        check(!adapter.step(record, "confirm", Collections.singletonList("denied")).isAccepted(),
                "false result is rejected");
    }

    private static void expectJsonError(String source) {
        try { JsonCodec.parse(source.getBytes(StandardCharsets.UTF_8)); throw new AssertionError("expected malformed JSON: " + source); }
        catch (JsonCodec.JsonException expected) { }
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    public static final class MutableAccount {
        private long balance;
        private long minBalance;
        private boolean frozen;
        @SaulInit public MutableAccount(long balance, long minBalance) { this.balance = balance; this.minBalance = minBalance; }
        public long getBalance() { return balance; }
        public long getMinBalance() { return minBalance; }
        public boolean isFrozen() { return frozen; }
        public void deposit(long amount) { if (amount < 0) throw new IllegalArgumentException("negative_deposit"); balance += amount; }
        public void withdraw(long amount) { if (balance - amount < minBalance) throw new IllegalStateException("insufficient_funds"); balance -= amount; }
        public void customReject() { throw new FixtureRejection("fixture_rejection"); }
        public void explode() { throw new ArithmeticException("bug"); }
    }

    public static final class ImmutableAccount {
        private final long balance;
        @SaulInit public ImmutableAccount(long balance) { this.balance = balance; }
        public long balance() { return balance; }
        @SaulAction("credit") public ImmutableAccount add(long amount) { return new ImmutableAccount(balance + amount); }
    }

    public record RecordAccount(long balance, long minBalance) {
        @SaulInit public RecordAccount {}
        @SaulAction(rejectOnFalse = true)
        public boolean confirm(String choice) { return "allowed".equals(choice); }
    }

    @SaulContract(rejections = {
        @SaulContract.Rejection(action = "withdraw", exception = IllegalStateException.class, reason = "frozen"),
        @SaulContract.Rejection(action = "withdraw", exception = IllegalStateException.class, reason = "insufficient_funds")
    })
    public static final class AmbiguousFixture {
        @SaulSubject public MutableAccount createSubject(@SaulInit long initial, long minimum) {
            return new MutableAccount(initial, minimum);
        }
    }

    @SaulContract(rejectedExceptions = {FixtureRejection.class})
    public static final class Fixture {
        @SaulSubject public MutableAccount createSubject(@SaulInit long initial, long minimum) {
            return new MutableAccount(initial, minimum);
        }
    }
    public static final class FixtureRejection extends RuntimeException {
        private static final long serialVersionUID = 1L;
        FixtureRejection(String message) { super(message); }
    }
}
