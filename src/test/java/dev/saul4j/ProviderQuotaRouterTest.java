package dev.saul4j;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ProviderQuotaRouterTest {
    private static final String MACHINE = "ProviderQuotaRouter";
    private static final Map<String, Boolean> INITIAL = Map.of("alpha", true, "beta", true);

    @Test
    void correctRouterRemovesAndCleansUpBothIndexes() {
        Fixture correct = new Fixture(Variant.CORRECT);
        SaulVerifier.verify(correct);
        assertCleaned(correct, "remove", Topic.ALPHA);
        assertCleaned(correct, "fallback", Topic.BETA);
        correct.assertAllStoresClosed();
    }

    private static void assertCleaned(Fixture fixture, String action, Topic topic) {
        assertTrue(fixture.observations.stream().anyMatch(observation ->
                observation.matches(action, topic)
                        && !observation.primary().get(topic.field)
                        && !observation.reverse().get(topic.field)));
    }

    @Test
    void detectsResurrectedReverseEntryAfterPrimaryDeletion() throws Exception {
        Fixture mutant = new Fixture(Variant.RESTORE_REVERSE);
        SaulViolation violation = SaulVerifier.assertViolation(mutant, identity ->
                isStaleField(identity, "remove", "reverse", Topic.ALPHA));
        assertEquals(List.of("reverse", "alpha"), violation.getFieldPath());
        assertTrue(mutant.observations.stream().anyMatch(observation ->
                observation.matches("remove", Topic.ALPHA)
                        && !observation.primary().get("alpha")
                        && observation.reverse().get("alpha")));
        assertOriginalAndBestReplays(violation, mutant, "remove", "accepted");
    }

    @Test
    void detectsStalePrimaryAssignmentAfterQuotaRejection() throws Exception {
        Fixture mutant = new Fixture(Variant.LEAVE_PRIMARY);
        SaulViolation violation = SaulVerifier.assertViolation(mutant, identity ->
                isStaleField(identity, "fallback", "primary", Topic.BETA));
        assertEquals(List.of("primary", "beta"), violation.getFieldPath());
        assertTrue(mutant.observations.stream().anyMatch(observation ->
                observation.matches("fallback", Topic.BETA)
                        && observation.primary().get("beta")
                        && !observation.reverse().get("beta")
                        && "out_of_quota".equals(observation.reason())));
        assertInstanceOf(OutOfQuota.class, violation.getBestEvidence().getCause().orElseThrow());
        assertOriginalAndBestReplays(violation, mutant, "fallback", "rejected");
    }

    private static boolean isStaleField(SaulViolation.Identity identity, String action, String store, Topic topic) {
        return MACHINE.equals(identity.getMachine())
                && action.equals(identity.getAction())
                && "field_mismatch".equals(identity.getKind())
                && identity.getFieldPath().equals(List.of(store, topic.field))
                && "boolean:false".equals(identity.getExpectedCategory())
                && "boolean:true".equals(identity.getActualCategory());
    }

    private static void assertOriginalAndBestReplays(SaulViolation violation, Fixture mutant,
                                                      String action, String status) throws Exception {
        assertEquals(false, violation.getOriginalEvidence().getExpected());
        assertEquals(true, violation.getOriginalEvidence().getActual());
        assertEquals(false, violation.getBestEvidence().getExpected());
        assertEquals(true, violation.getBestEvidence().getActual());
        List<?> original = steps(violation.getOriginalTrace());
        List<?> best = steps(violation.getBestTrace());
        assertTrue(original.size() > best.size());
        assertEquals(1, best.size());
        Map<?, ?> step = (Map<?, ?>) best.get(0);
        Map<?, ?> input = (Map<?, ?>) step.get("action");
        assertEquals(action, input.get("name"));
        assertEquals(List.of(), input.get("args"));
        Map<?, ?> expected = (Map<?, ?>) step.get("expected");
        assertEquals(status, expected.get("status"));
        if ("rejected".equals(status)) assertEquals("out_of_quota", expected.get("reason"));

        mutant.assertAllStoresClosed();
        Fixture correct = new Fixture(Variant.CORRECT);
        SaulVerifier.verify(correct);
        replayExactInputs(correct, violation.getOriginalTrace());
        replayExactInputs(correct, violation.getBestTrace());
        correct.assertAllStoresClosed();
    }

    private static List<?> steps(Map<String, Object> trace) {
        return (List<?>) trace.get("steps");
    }

    // Exercise the exact original and minimized inputs on a fresh correct service.
    private static void replayExactInputs(Fixture fixture, Map<String, Object> trace) throws Exception {
        assertEquals(List.of(), trace.get("init_args"));
        try (SaulReplayScope scope = new SaulReplayScope()) {
            Router router = fixture.subject(scope);
            for (Object value : steps(trace)) {
                Map<?, ?> step = (Map<?, ?>) value;
                Map<?, ?> input = (Map<?, ?>) step.get("action");
                Map<?, ?> expected = (Map<?, ?>) step.get("expected");
                assertEquals(List.of(), input.get("args"));
                switch ((String) input.get("name")) {
                    case "remove" -> {
                        assertEquals("accepted", expected.get("status"));
                        router.remove();
                    }
                    case "fallback" -> {
                        assertEquals("rejected", expected.get("status"));
                        assertEquals("out_of_quota", expected.get("reason"));
                        assertThrows(OutOfQuota.class, router::fallback);
                    }
                    default -> fail("Unexpected route action " + input);
                }
                Map<?, ?> state = (Map<?, ?>) expected.get("state");
                assertEquals(state.get("primary"), router.primary());
                assertEquals(state.get("reverse"), router.reverse());
            }
        }
    }

    enum Account { FIRST, SECOND }

    enum Topic {
        ALPHA("alpha", Account.FIRST),
        BETA("beta", Account.SECOND);

        final String field;
        final Account account;

        Topic(String field, Account account) {
            this.field = field;
            this.account = account;
        }
    }

    enum Variant { CORRECT, RESTORE_REVERSE, LEAVE_PRIMARY }

    @SaulContract(
            laws = "contracts/ProviderQuotaRouter.laws.saul",
            proof = "contracts/ProviderQuotaRouter.proof.saul",
            machine = MACHINE,
            traces = 24,
            maxSteps = 8,
            rejections = @SaulContract.Rejection(
                    action = "fallback", exception = OutOfQuota.class, reason = "out_of_quota"))
    static final class Fixture {
        final Variant variant;
        final List<PrimaryStore> primaries = new ArrayList<>();
        final List<ReverseStore> reverses = new ArrayList<>();
        final List<Observation> observations = new ArrayList<>();

        Fixture(Variant variant) {
            this.variant = variant;
        }

        @SaulSubject
        Router subject(SaulReplayScope scope) {
            PrimaryStore primary = scope.register(new PrimaryStore());
            ReverseStore reverse = scope.register(new ReverseStore());
            primaries.add(primary);
            reverses.add(reverse);
            for (Topic topic : Topic.values()) {
                primary.assignments.put(topic, topic.account);
                reverse.add(topic.account, topic);
            }
            Router router = new Router(this, primary, reverse);
            assertEquals(INITIAL, router.primary());
            assertEquals(INITIAL, router.reverse());
            return router;
        }

        void assertAllStoresClosed() {
            assertTrue(primaries.size() > 1);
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

    static final class Router {
        private final Fixture fixture;
        private final PrimaryStore primary;
        private final ReverseStore reverse;
        private final ExhaustedProvider provider = new ExhaustedProvider();

        Router(Fixture fixture, PrimaryStore primary, ReverseStore reverse) {
            this.fixture = fixture;
            this.primary = primary;
            this.reverse = reverse;
        }

        @SaulAction
        public void remove() {
            Topic topic = Topic.ALPHA;
            Account removed = primary.assignments.remove(topic);
            reverse.remove(topic.account, topic);
            if (fixture.variant == Variant.RESTORE_REVERSE && removed != null) reverse.add(removed, topic);
            recordObservation("remove", topic, null);
        }

        @SaulAction
        public void fallback() {
            Topic topic = Topic.BETA;
            if (provider.hasCapacity(topic.account)) throw new AssertionError("Fixture provider must be exhausted");
            reverse.remove(topic.account, topic);
            if (fixture.variant != Variant.LEAVE_PRIMARY) primary.assignments.remove(topic);
            recordObservation("fallback", topic, "out_of_quota");
            throw new OutOfQuota();
        }

        @SaulField("primary")
        public Map<String, Boolean> primary() {
            return Map.of("alpha", primary.assignments.get(Topic.ALPHA) == Account.FIRST,
                    "beta", primary.assignments.get(Topic.BETA) == Account.SECOND);
        }

        @SaulField("reverse")
        public Map<String, Boolean> reverse() {
            return Map.of("alpha", reverse.contains(Account.FIRST, Topic.ALPHA),
                    "beta", reverse.contains(Account.SECOND, Topic.BETA));
        }

        private void recordObservation(String action, Topic topic, String reason) {
            fixture.observations.add(new Observation(action, topic, reason, primary(), reverse()));
        }
    }

    private record Observation(String action, Topic topic, String reason,
                               Map<String, Boolean> primary, Map<String, Boolean> reverse) {
        boolean matches(String expectedAction, Topic expectedTopic) {
            return expectedAction.equals(action) && expectedTopic == topic;
        }
    }

    private static final class PrimaryStore implements AutoCloseable {
        final Map<Topic, Account> assignments = new EnumMap<>(Topic.class);
        int closes;

        @Override public void close() {
            closes++;
            assignments.clear();
        }
    }

    private static final class ReverseStore implements AutoCloseable {
        final Map<Account, EnumSet<Topic>> topics = new EnumMap<>(Account.class);
        int closes;

        void add(Account account, Topic topic) {
            topics.computeIfAbsent(account, ignored -> EnumSet.noneOf(Topic.class)).add(topic);
        }

        void remove(Account account, Topic topic) {
            EnumSet<Topic> accountTopics = topics.get(account);
            if (accountTopics == null) return;
            accountTopics.remove(topic);
            if (accountTopics.isEmpty()) topics.remove(account);
        }

        boolean contains(Account account, Topic topic) {
            EnumSet<Topic> accountTopics = topics.get(account);
            return accountTopics != null && accountTopics.contains(topic);
        }

        @Override public void close() {
            closes++;
            topics.clear();
        }
    }

    private static final class ExhaustedProvider {
        boolean hasCapacity(Account account) { return false; }
    }

    static final class OutOfQuota extends RuntimeException {
        private static final long serialVersionUID = 1L;

        OutOfQuota() { super("Fallback provider has no capacity"); }
    }
}
