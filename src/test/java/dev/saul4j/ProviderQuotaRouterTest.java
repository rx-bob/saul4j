package dev.saul4j;

import dev.saul4j.generated.ProviderQuotaRouterAdapter;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Account;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.OptionAccount;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.ResultNatSymbol;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Selectors.Actions;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Selectors.Fields;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Topic;
import dev.saul4j.internal.ConformanceRunner;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.TypedMachineBinding;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class ProviderQuotaRouterTest {
    static final String MACHINE = "ProviderQuotaRouter";
    static final String LAWS = "contracts/ProviderQuotaRouter.laws.saul";
    static final String PROOF = "contracts/ProviderQuotaRouter.proof.saul";
    static final String EXPIRY = ProviderQuotaRouterAdapter.Laws.REROUTES_AFTER_EXPIRY;

    @Test
    void canonicalRouterConformsAndCatchesBothCleanupMutations(@TempDir Path temp) throws Exception {
        Fixture correct = new Fixture(Variant.CORRECT);
        SaulVerifier.verify(correct);
        correct.assertAllStoresClosed();

        Fixture reverse = new Fixture(Variant.RESTORE_REVERSE);
        var removedEntry = Fields.reverse().at(Topic.T1);
        SaulViolation removed = SaulVerifier.assertViolation(reverse, failure ->
                Actions.onRemove().test(failure)
                        && removedEntry.asNone().expects(failure) && removedEntry.asSome().observes(failure));
        SaulViolation raw = SaulVerifier.assertViolation(new Fixture(Variant.RESTORE_REVERSE), failure ->
                MACHINE.equals(failure.getMachine()) && "remove".equals(failure.getAction())
                        && "field_mismatch".equals(failure.getKind())
                        && failure.getFieldPath().equals(List.of("reverse", "t1"))
                        && "variant:none".equals(failure.getExpectedCategory())
                        && "variant:some".equals(failure.getActualCategory()));
        assertEquals(raw.getOriginalEvidence().getVerdict(), removed.getOriginalEvidence().getVerdict());
        assertEquals(raw.getBestEvidence().getVerdict(), removed.getBestEvidence().getVerdict());
        assertEquals(raw.getLocation(), removed.getLocation());
        assertFalse(Fields.reverse().at(Topic.T2).test(removed.getIdentity()));
        assertFalse(Fields.primary().at(Topic.T1).test(removed.getIdentity()));
        assertTrue(reverse.writes.stream().anyMatch(event -> event.action().equals("remove") && event.topic() == Topic.T1
                && event.primary() == null && event.reverse() == Account.FIRST));
        assertTrue(steps(removed.getBestTrace()).size() <= steps(removed.getOriginalTrace()).size());
        assertEquals(Map.of("$variant", "some", "$args", List.of(variant(Account.FIRST))),
                removed.getBestEvidence().getActual());
        reverse.assertAllStoresClosed();

        Fixture stale = new Fixture(Variant.LEAVE_PRIMARY);
        var staleEntry = Fields.primary().at(Topic.T2);
        SaulViolation fallback = SaulVerifier.assertViolation(stale, failure ->
                Actions.onFallback().test(failure)
                        && staleEntry.asNone().expects(failure) && staleEntry.asSome().observes(failure));
        assertTrue(stale.writes.stream().anyMatch(event -> event.action().equals("fallback") && event.topic() == Topic.T2
                && event.primary() == Account.SECOND && event.reverse() == null && "out_of_quota".equals(event.reason())));
        assertTrue(steps(fallback.getBestTrace()).size() <= steps(fallback.getOriginalTrace()).size());
        assertEquals(Map.of("$variant", "some", "$args", List.of(variant(Account.SECOND))),
                fallback.getBestEvidence().getActual());
        List<?> observations = (List<?>) fallback.getBestTrace().get("observations");
        Map<?, ?> terminal = (Map<?, ?>) observations.get(observations.size() - 1);
        Map<?, ?> rejection = (Map<?, ?>) terminal.get("observation");
        assertEquals("rejected", rejection.get("status"));
        assertEquals("out_of_quota", rejection.get("reason"));
        stale.assertAllStoresClosed();

        Fixture replay = new Fixture(Variant.CORRECT);
        String contractId = directRun(replay).verifyWithCoverage().getContractId();
        int index = 0;
        for (SaulViolation mutation : List.of(removed, fallback)) {
            for (Map<String, Object> trace : List.of(mutation.getOriginalTrace(), mutation.getBestTrace())) {
                Path witness = temp.resolve("cleanup-" + index++ + ".json");
                save(witness, contractId, replayInputs(trace));
                directRun(replay).withWitness(new SaulWitnessOptions(witness, 0, 0, 0)).verifyWithCoverage();
            }
        }
        replay.assertAllStoresClosed();
    }

    @Test
    void synthesizesSameTopicExpiryAndReplaysCacheMutation(@TempDir Path temp) throws Exception {
        Path witness = temp.resolve("expiry.json");
        Fixture correct = new Fixture(Variant.CORRECT);
        SaulCoverageException exhausted = assertThrows(SaulCoverageException.class,
                () -> expiryRun(correct).withWitness(new SaulWitnessOptions(witness, 7, 1000, 20)).verifyWithCoverage());
        assertEquals(SaulCoverageReport.Status.UNHIT, exhausted.getReport().statusOf(EXPIRY).getStatus());
        assertFalse(Files.exists(witness));

        SaulCoverageReport reached = expiryRun(correct).withWitness(new SaulWitnessOptions(witness, 10, 50000, 20)).verifyWithCoverage();
        assertEquals(SaulCoverageReport.Status.HIT, reached.statusOf(EXPIRY).getStatus());
        assertTrue(correct.queries.stream().anyMatch(event -> event.topic() == Topic.T1 && event.account() == Account.SECOND
                && event.previous() == Account.FIRST && event.previousTtl() == 0 && event.ttl() > 0));
        assertTrue(Files.readString(witness).contains(EXPIRY));

        Fixture stale = new Fixture(Variant.STALE_CACHE);
        var routedAccount = Fields.primary().at(Topic.T1).asSome().value();
        SaulViolation expiry = expiryRun(stale).replayOnly(witness).assertViolation(failure ->
                Actions.onRoute().test(failure)
                        && routedAccount.asSecond().expects(failure) && routedAccount.asFirst().observes(failure));
        assertTrue(steps(expiry.getBestTrace()).size() <= steps(expiry.getOriginalTrace()).size());
        long days = steps(expiry.getBestTrace()).stream().filter(step -> actionName(step).equals("advance_day")).count();
        assertTrue(days >= 7);
        stale.assertAllStoresClosed();
    }

    @Test
    void daySixRepeatLeavesDaySevenExpiredAndOnlySameTopicHits(@TempDir Path temp) throws Exception {
        String contractId = directRun(new Fixture(Variant.CORRECT)).verifyWithCoverage().getContractId();
        List<Map<String, Object>> steps = expiryPrefix();
        steps.add(action("route", variant(Topic.T1)));
        steps.add(environment("advance_day"));
        steps.add(action("route", variant(Topic.T1)));

        Path sameTopic = temp.resolve("same-topic.json");
        save(sameTopic, contractId, steps);
        Fixture router = new Fixture(Variant.CORRECT);
        byte[] saved = Files.readAllBytes(sameTopic);
        expiryRun(router).replayOnly(sameTopic).verify();
        assertArrayEquals(saved, Files.readAllBytes(sameTopic));
        assertEquals(2, router.queries.size());
        QueryEvent daySix = router.queries.get(0);
        assertEquals(Account.FIRST, daySix.account());
        assertEquals(1, daySix.ttl());
        assertEquals(30, daySix.used());
        assertEquals(new Query(0, null), daySix.result());
        QueryEvent daySeven = router.queries.get(1);
        assertEquals(Account.FIRST, daySeven.previous());
        assertEquals(0, daySeven.previousTtl());
        assertEquals(Account.SECOND, daySeven.account());
        assertEquals(new Query(0, null), daySeven.result());

        Path distinct = temp.resolve("distinct-topic.json");
        steps.set(steps.size() - 1, action("route", variant(Topic.T3)));
        save(distinct, contractId, steps);
        SaulCoverageException unhit = assertThrows(SaulCoverageException.class,
                () -> expiryRun(new Fixture(Variant.CORRECT)).replayOnly(distinct).verifyWithCoverage());
        assertEquals(SaulCoverageReport.Status.UNHIT, unhit.getReport().statusOf(EXPIRY).getStatus());
    }

    @Test
    void unusableWitnessesNeverConstructTheSubject(@TempDir Path temp) throws Exception {
        Fixture fixture = new Fixture(Variant.CORRECT);
        String contractId = directRun(fixture).verifyWithCoverage().getContractId();
        Path file = temp.resolve("saved.json");
        SaulVerifier.Run run = SaulVerifier.forMachine(fixture).requiredCoverage(EXPIRY).replayOnly(file);
        assertTrue(assertThrows(SaulVerificationException.class, run::verify).getMessage().contains("Missing"));
        Files.writeString(file, "{");
        assertTrue(assertThrows(SaulVerificationException.class, run::verify).getMessage().contains("Cannot read"));
        save(file, "another-contract", List.of());
        assertTrue(assertThrows(SaulVerificationException.class, run::verify).getMessage().contains("Stale"));
        Files.write(file, dev.saul4j.internal.JsonCodec.write(Map.of("version", 1, "machine", MACHINE,
                "contract_id", contractId, "entries", List.of())));
        assertTrue(assertThrows(SaulVerificationException.class, run::verify).getMessage().contains("Empty"));
        save(file, contractId, List.of());
        assertTrue(assertThrows(SaulVerificationException.class, () -> run.requiredCoverage("other").verify())
                .getMessage().contains("No applicable"));
        Map<String, Object> valid = Map.of("target", EXPIRY, "init_args", List.of(),
                "steps", List.of(action("route", variant(Topic.T1))));
        Map<String, Object> invalid = Map.of("target", EXPIRY, "init_args", List.of(),
                "steps", List.of(environment("advance_day"), action("validate_capacity", -1L)));
        Files.write(file, JsonCodec.write(Map.of("version", 1, "machine", MACHINE,
                "contract_id", contractId, "entries", List.of(valid, invalid))));
        SaulVerificationException typed = assertThrows(SaulVerificationException.class,
                () -> run.requiredCoverage(EXPIRY).verify());
        assertTrue(typed.getMessage().contains("validate witness"), typed.getMessage());
        assertTrue(typed.getMessage().contains("\"step\":2"), typed.getMessage());

        save(file, contractId, List.of(environment("route", variant(Topic.T1))));
        assertTrue(assertThrows(SaulVerificationException.class, run::verify).getMessage().contains("\"step\":1"));
        assertTrue(fixture.primaries.isEmpty());
    }

    @Test
    void replayOnlySkipsGenerationAndRetainsExactOriginalInputs(@TempDir Path temp) throws Exception {
        String contractId = directRun(new Fixture(Variant.CORRECT)).verifyWithCoverage().getContractId();
        List<Map<String, Object>> saved = expiryPrefix();
        saved.add(environment("advance_day"));
        saved.add(action("route", variant(Topic.T1)));
        Path witness = temp.resolve("saved.json");
        save(witness, contractId, saved);

        NativeBackend nativeBackend = NativeLoader.load();
        NativeBackend replayBackend = (NativeBackend) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {NativeBackend.class}, (proxy, method, args) -> {
                    assertFalse(List.of("machineGenerateTraces", "replayNextAction", "coverageSearch")
                            .contains(method.getName()), method.getName());
                    try {
                        return method.invoke(nativeBackend, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        byte[] laws = source(LAWS);
        byte[] proof = source(PROOF);
        SaulWitnessOptions options = SaulWitnessOptions.replayOnly(witness);
        Fixture correct = new Fixture(Variant.CORRECT);
        ConformanceRunner positive = new ConformanceRunner(replayBackend, new TypedMachineBinding(correct));
        assertTrue(positive.verifyWithCoverage(LAWS, laws, PROOF, proof,
                MACHINE, 42, 100, 25, List.of(EXPIRY), options).requirementsMet());
        correct.assertAllStoresClosed();

        Fixture stale = new Fixture(Variant.STALE_CACHE);
        ConformanceRunner runner = new ConformanceRunner(replayBackend, new TypedMachineBinding(stale));
        SaulViolation violation = runner.assertViolation(LAWS, laws, PROOF, proof,
                MACHINE, 42, 100, 25, failure -> failure.isKind(SaulViolation.Kind.FIELD_MISMATCH),
                List.of(EXPIRY), options);
        assertEquals(List.of(), violation.getOriginalTrace().get("init_args"));
        assertEquals(saved, steps(violation.getOriginalTrace()));
        assertTrue(steps(violation.getBestTrace()).size() <= saved.size());
        stale.assertAllStoresClosed();
    }

    private static byte[] source(String name) throws Exception {
        return Files.readAllBytes(Path.of(ProviderQuotaRouterTest.class.getResource("/" + name).toURI()));
    }

    @Test
    void exercisesQuotaAndShuffledThirdTopic(@TempDir Path temp) throws Exception {
        Fixture direct = new Fixture(Variant.CORRECT);
        String contractId = directRun(direct).verifyWithCoverage().getContractId();
        Path quota = temp.resolve("quota.json");
        save(quota, contractId, List.of(action("route", variant(Topic.T1)),
                action("fallback", variant(Topic.T3), variant(Account.FIRST)),
                action("validate_capacity", 30L), action("validate_capacity", 31L)));
        directRun(direct).withWitness(new SaulWitnessOptions(quota, 0, 0, 0)).verifyWithCoverage();
        assertEquals(new Query(0, null), direct.queries.get(0).result());
        assertEquals(30, direct.queries.get(0).used());
        assertEquals(new Query(0, "out_of_quota"), direct.queries.get(1).result());
        assertEquals(List.of(BigInteger.valueOf(30), BigInteger.valueOf(31)), direct.capacityInputs);

        List<Map<String, Object>> available = new ArrayList<>();
        for (int day = 0; day < 7; ++day) available.add(environment("advance_day"));
        available.add(environment("external_query", variant(Account.FIRST), variant(Topic.T3)));
        available.add(environment("external_query", variant(Account.SECOND), variant(Topic.T3)));
        available.add(action("route", variant(Topic.T3)));
        Path shuffled = temp.resolve("shuffled.json");
        save(shuffled, contractId, available);
        direct.queries.clear();
        for (int replay = 0; replay < 12; ++replay) {
            directRun(direct).withWitness(new SaulWitnessOptions(shuffled, 0, 0, 0)).verifyWithCoverage();
        }
        EnumSet<Account> accounts = EnumSet.noneOf(Account.class);
        for (QueryEvent query : direct.queries) {
            assertEquals(Topic.T3, query.topic());
            assertEquals(new Query(0, null), query.result());
            accounts.add(query.account());
        }
        assertEquals(EnumSet.allOf(Account.class), accounts);

        for (Account soleAccount : Account.values()) {
            Account revoked = soleAccount == Account.FIRST ? Account.SECOND : Account.FIRST;
            List<Map<String, Object>> forced = new ArrayList<>(available);
            forced.add(forced.size() - 1, environment("revoke", variant(revoked)));
            Path single = temp.resolve("only-" + soleAccount + ".json");
            save(single, contractId, forced);
            direct.queries.clear();
            directRun(direct).withWitness(new SaulWitnessOptions(single, 0, 0, 0)).verifyWithCoverage();
            assertEquals(1, direct.queries.size());
            assertEquals(soleAccount, direct.queries.get(0).account());
            assertEquals(new Query(0, null), direct.queries.get(0).result());
        }
        direct.assertAllStoresClosed();
    }

    private static List<Map<String, Object>> expiryPrefix() {
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(environment("advance_day"));
        steps.add(environment("external_query", variant(Account.SECOND), variant(Topic.T1)));
        for (int day = 1; day < 6; ++day) steps.add(environment("advance_day"));
        return steps;
    }

    private static void save(Path path, String contractId, List<Map<String, Object>> steps) throws Exception {
        Map<String, Object> entry = Map.of("target", EXPIRY, "init_args", List.of(), "steps", steps);
        Files.write(path, dev.saul4j.internal.JsonCodec.write(Map.of("version", 1, "machine", MACHINE,
                "contract_id", contractId, "entries", List.of(entry))));
    }

    static Map<String, Object> action(String name, Object... args) {
        return Map.of("action", Map.of("name", name, "args", List.of(args)));
    }

    static Map<String, Object> environment(String name, Object... args) {
        return Map.of("action", Map.of("name", name, "args", List.of(args)), "environment", true);
    }

    private static List<?> steps(Map<String, Object> trace) { return (List<?>) trace.get("steps"); }

    private static List<Map<String, Object>> replayInputs(Map<String, Object> trace) {
        List<Map<String, Object>> inputs = new ArrayList<>();
        for (Object value : steps(trace)) {
            Map<?, ?> step = (Map<?, ?>) value;
            Map<?, ?> action = (Map<?, ?>) step.get("action");
            Object[] args = ((List<?>) action.get("args")).toArray();
            String name = actionName(step);
            inputs.add(Boolean.TRUE.equals(step.get("environment")) ? environment(name, args) : action(name, args));
        }
        return inputs;
    }

    private static String actionName(Object step) {
        return (String) ((Map<?, ?>) ((Map<?, ?>) step).get("action")).get("name");
    }

    static dev.saul4j.internal.TypedMachineBinding portabilityBinding(boolean stalePrimary) {
        return new dev.saul4j.internal.TypedMachineBinding(new Fixture(stalePrimary ? Variant.LEAVE_PRIMARY : Variant.CORRECT));
    }

    enum Variant { CORRECT, RESTORE_REVERSE, LEAVE_PRIMARY, STALE_CACHE }

    @SaulContract(laws = LAWS, proof = PROOF, machine = MACHINE, traces = 30, maxSteps = 20)
    static class Fixture implements ProviderQuotaRouterAdapter<Router> {
        final Variant variant;
        final List<PrimaryStore> primaries = new ArrayList<>();
        final List<ReverseStore> reverses = new ArrayList<>();
        final List<WriteEvent> writes = new ArrayList<>();
        final List<QueryEvent> queries = new ArrayList<>();
        final List<BigInteger> capacityInputs = new ArrayList<>();
        final Random random = new Random(31);

        Fixture(Variant variant) { this.variant = variant; }

        @Override public SaulTransition<Router> initialize(InitArgs args, SaulReplayScope scope) {
            Context context = ProviderQuotaRouterAdapter.context(scope);
            PrimaryStore primary = context.register(new PrimaryStore());
            ReverseStore reverse = context.register(new ReverseStore());
            primaries.add(primary);
            reverses.add(reverse);
            Router router = new Router(this, primary, reverse, new Provider(context.world(), context.effects()));
            router.assign(Topic.T1, Account.FIRST);
            router.assign(Topic.T2, Account.SECOND);
            return SaulTransition.accepted(router);
        }

        @Override public SaulTransition<Router> remove(Router router, RemoveArgs args) {
            Topic topic = args.topic();
            Account previous = router.primary.assignments.get(topic);
            router.clear(topic);
            if (variant == Variant.RESTORE_REVERSE && previous != null) router.reverse.add(previous, topic);
            router.record("remove", topic, null);
            return SaulTransition.accepted(router);
        }

        @Override public SaulTransition<Router> route(Router router, RouteArgs args) {
            Topic topic = args.topic();
            Account current = router.primary.assignments.get(topic);
            if (current != null && router.provider.owned(current)) {
                if (variant == Variant.STALE_CACHE || router.provider.ttl(current, topic) > 0) {
                    if (variant == Variant.STALE_CACHE) {
                        router.record("route", topic, null);
                        return SaulTransition.accepted(router);
                    }
                    return router.reserveAndAssign("route", topic, current);
                }
            }

            List<Account> candidates = new ArrayList<>(List.of(Account.values()));
            candidates.removeIf(account -> !router.provider.owned(account));
            Collections.shuffle(candidates, random);
            for (Account account : candidates) {
                if (router.provider.ttl(account, topic) > 0) return router.reserveAndAssign("route", topic, account);
            }
            for (Account account : candidates) {
                if (router.provider.used(account) < 30) return router.reserveAndAssign("route", topic, account);
            }
            router.clear(topic);
            router.record("route", topic, "out_of_quota");
            return SaulTransition.rejected("out_of_quota");
        }

        @Override public SaulTransition<Router> fallback(Router router, FallbackArgs args) {
            return router.reserveAndAssign("fallback", args.topic(), args.account());
        }

        @Override public SaulTransition<Router> validateCapacity(Router router, ValidateCapacityArgs args) {
            capacityInputs.add(args.raw());
            if (args.raw().compareTo(BigInteger.valueOf(30)) > 0) return SaulTransition.rejected("capacity_out_of_range");
            return SaulTransition.accepted(router);
        }

        @Override public Observation observe(Router router) {
            Map<Topic, OptionAccount> primary = new EnumMap<>(Topic.class);
            Map<Topic, OptionAccount> reverse = new EnumMap<>(Topic.class);
            for (Topic topic : Topic.values()) {
                primary.put(topic, option(router.primary.assignments.get(topic)));
                reverse.put(topic, option(router.reverse.get(topic)));
            }
            return new Observation() {
                @Override public Map<Topic, OptionAccount> primary() { return primary; }
                @Override public Map<Topic, OptionAccount> reverse() { return reverse; }
            };
        }

        private static OptionAccount option(Account account) {
            return OptionAccount.ofNullable(account);
        }

        void assertAllStoresClosed() {
            assertFalse(primaries.isEmpty());
            assertEquals(primaries.size(), reverses.size());
            for (PrimaryStore primary : primaries) {
                assertEquals(1, primary.closes);
                assertTrue(primary.assignments.isEmpty());
            }
            for (ReverseStore reverse : reverses) {
                assertEquals(1, reverse.closes);
                assertTrue(reverse.topics.isEmpty());
            }
        }
    }

    private static SaulVerifier.Run directRun(Fixture fixture) {
        return SaulVerifier.forMachine(fixture).traces(0).maxSteps(0);
    }

    private static SaulVerifier.Run expiryRun(Fixture fixture) {
        return directRun(fixture).requiredCoverage(EXPIRY);
    }

    static final class Router {
        final Fixture fixture;
        final PrimaryStore primary;
        final ReverseStore reverse;
        final Provider provider;

        Router(Fixture fixture, PrimaryStore primary, ReverseStore reverse, Provider provider) {
            this.fixture = fixture;
            this.primary = primary;
            this.reverse = reverse;
            this.provider = provider;
        }

        void assign(Topic topic, Account account) {
            clear(topic);
            primary.assignments.put(topic, account);
            reverse.add(account, topic);
        }

        void clear(Topic topic) {
            primary.assignments.remove(topic);
            reverse.remove(topic);
        }

        SaulTransition<Router> reserveAndAssign(String action, Topic topic, Account account) {
            Account previous = primary.assignments.get(topic);
            int previousTtl = previous == null ? 0 : provider.ttl(previous, topic);
            int ttl = provider.ttl(account, topic);
            int used = provider.used(account);
            Query result = provider.query(account, topic);
            fixture.queries.add(new QueryEvent(topic, account, previous, previousTtl, ttl, used, result));
            if (result.reason() != null) {
                reverse.remove(topic);
                if (fixture.variant != Variant.LEAVE_PRIMARY || !"fallback".equals(action)) primary.assignments.remove(topic);
                record(action, topic, result.reason());
                return SaulTransition.rejected(result.reason());
            }
            assign(topic, account);
            record(action, topic, null);
            return SaulTransition.accepted(this);
        }

        void record(String action, Topic topic, String reason) {
            fixture.writes.add(new WriteEvent(action, topic, primary.assignments.get(topic), reverse.get(topic), reason));
        }
    }

    record WriteEvent(String action, Topic topic, Account primary, Account reverse, String reason) {}
    record QueryEvent(Topic topic, Account account, Account previous, int previousTtl, int ttl, int used, Query result) {}
    record Query(int charged, String reason) {}

    static final class PrimaryStore implements AutoCloseable {
        final Map<Topic, Account> assignments = new EnumMap<>(Topic.class);
        int closes;

        @Override public void close() {
            closes++;
            assignments.clear();
        }
    }

    static final class ReverseStore implements AutoCloseable {
        final Map<Account, EnumSet<Topic>> topics = new EnumMap<>(Account.class);
        int closes;

        void add(Account account, Topic topic) {
            topics.computeIfAbsent(account, ignored -> EnumSet.noneOf(Topic.class)).add(topic);
        }

        void remove(Topic topic) {
            topics.values().removeIf(assigned -> {
                assigned.remove(topic);
                return assigned.isEmpty();
            });
        }

        Account get(Topic topic) {
            for (Map.Entry<Account, EnumSet<Topic>> entry : topics.entrySet()) {
                if (entry.getValue().contains(topic)) return entry.getKey();
            }
            return null;
        }

        @Override public void close() {
            closes++;
            topics.clear();
        }
    }

    static final class Provider {
        private final ProviderQuotaRouterAdapter.World world;
        private final ProviderQuotaRouterAdapter.Effects effects;

        Provider(ProviderQuotaRouterAdapter.World world, ProviderQuotaRouterAdapter.Effects effects) {
            this.world = world;
            this.effects = effects;
        }

        boolean owned(Account account) { return account == Account.FIRST ? world.firstOwned() : world.secondOwned(); }

        int ttl(Account account, Topic topic) {
            Map<Topic, BigInteger> leases = account == Account.FIRST ? world.firstTtl() : world.secondTtl();
            return leases.get(topic).intValueExact();
        }

        int used(Account account) {
            return (account == Account.FIRST ? world.firstUsed() : world.secondUsed()).intValueExact();
        }

        Query query(Account account, Topic topic) {
            ResultNatSymbol result = effects.providerQuery(account, topic);
            if (result.isOk()) return new Query(result.okValue().intValueExact(), null);
            return new Query(0, result.errValue());
        }
    }

    static Map<String, Object> variant(Enum<?> value) {
        return Map.of("$variant", key(value), "$args", List.of());
    }

    private static String key(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}
