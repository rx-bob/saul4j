package dev.saul4j;

import dev.saul4j.generated.FiniteTopicRouterAdapter;
import dev.saul4j.internal.JsonCodec;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FiniteMapAdapterTest {
    @Test
    void generatedMapsMatchRegardlessOfInsertionOrderAndRouteTheThirdTopic() {
        Router forward = new Router(false, false);
        Router reverse = new Router(true, false);
        SaulVerifier.verify(forward);
        SaulVerifier.verify(reverse);
        assertTrue(forward.thirdTopicRoutes > 0);
        assertEquals(forward.thirdTopicRoutes, reverse.thirdTopicRoutes);
    }

    @Test
    void generatedSnapshotsKeepDeclaredOrderAndReportMissingKeys() throws Throwable {
        Router router = new Router(true, false);
        Map<FiniteTopicRouterAdapter.Topic, BigInteger> priorities = new LinkedHashMap<>();
        priorities.put(FiniteTopicRouterAdapter.Topic.T3, BigInteger.valueOf(4));
        priorities.put(FiniteTopicRouterAdapter.Topic.T1, BigInteger.valueOf(9));
        priorities.put(FiniteTopicRouterAdapter.Topic.T2, BigInteger.valueOf(17));
        var args = FiniteTopicRouterAdapter.InitArgs.builder().priorities(priorities).build();
        try (SaulReplayScope scope = new SaulReplayScope()) {
            Router.Stores stores = router.initialize(args, scope).getSubject();
            var route = FiniteTopicRouterAdapter.RouteArgs.builder()
                    .topic(FiniteTopicRouterAdapter.Topic.T3)
                    .account(FiniteTopicRouterAdapter.Account.FIRST).build();
            router.route(stores, route);
            Map<String, Object> snapshot = router.snapshot(stores);
            assertEquals("{\"t2\":17,\"t1\":9,\"t3\":4}", JsonCodec.writeString(snapshot.get("priorities")));
            Map<?, ?> routing = (Map<?, ?>) snapshot.get("routing");
            assertEquals(List.of("t2", "t1", "t3"), new ArrayList<>(routing.keySet()));
            assertEquals(Map.of("$variant", "some", "$args", List.of(Map.of("$variant", "first", "$args", List.of()))),
                    routing.get("t3"));
        }

        SaulViolation violation = SaulVerifier.assertViolation(new Router(false, true),
                identity -> identity.getAction().equals("init") && identity.getKind().equals("host_crash"));
        assertTrue(violation.getBestEvidence().getCause().orElseThrow().getMessage().contains("all 3 map keys"));
    }

    @SaulContract(laws = "contracts/FiniteTopicRouter.laws.saul", proof = "contracts/FiniteTopicRouter.proof.saul",
            machine = "FiniteTopicRouter", traces = 16, maxSteps = 8, seed = 42)
    static final class Router implements FiniteTopicRouterAdapter<Router.Stores> {
        final boolean reverseInsertion;
        final boolean missingKey;
        int thirdTopicRoutes;

        Router(boolean reverseInsertion, boolean missingKey) {
            this.reverseInsertion = reverseInsertion;
            this.missingKey = missingKey;
        }

        @Override public SaulTransition<Stores> initialize(InitArgs args, SaulReplayScope scope) {
            Stores stores = new Stores();
            stores.priorities.putAll(args.priorities());
            List<Topic> order = new ArrayList<>(List.of(Topic.values()));
            if (reverseInsertion) Collections.reverse(order);
            for (Topic topic : order) {
                stores.routing.put(topic, OptionAccount.None.builder().build());
                stores.reverseIndex.put(topic, OptionAccount.None.builder().build());
            }
            return SaulTransition.accepted(stores);
        }

        @Override public SaulTransition<Stores> route(Stores stores, RouteArgs args) {
            if (args.topic() == Topic.T3) thirdTopicRoutes++;
            stores.routing.put(args.topic(), OptionAccount.Some.builder().value(args.account()).build());
            stores.reverseIndex.put(args.topic(), OptionAccount.Some.builder().value(args.account()).build());
            return SaulTransition.accepted(stores);
        }

        @Override public SaulTransition<Stores> prioritize(Stores stores, PrioritizeArgs args) {
            stores.priorities.clear();
            stores.priorities.putAll(args.priorities());
            return SaulTransition.accepted(stores);
        }

        @Override public Observation observe(Stores stores) {
            Map<Topic, BigInteger> priorities = new EnumMap<>(stores.priorities);
            if (missingKey) priorities.remove(Topic.T2);
            return State.builder().routing(stores.routing).reverseIndex(stores.reverseIndex).priorities(priorities).build();
        }

        static final class Stores {
            final Map<Topic, OptionAccount> routing = new LinkedHashMap<>();
            final Map<Topic, OptionAccount> reverseIndex = new LinkedHashMap<>();
            final EnumMap<Topic, BigInteger> priorities = new EnumMap<>(Topic.class);
        }
    }
}
