package dev.saul4j;

import dev.saul4j.generated.ProviderQuotaRouterAdapter;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Account;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Effects;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.ResultNatSymbol;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.Topic;
import dev.saul4j.generated.ProviderQuotaRouterAdapter.World;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.MachineAdapter.StepResult;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import dev.saul4j.internal.ReplayBinding;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PortableRouterReplayTest {
    private static final String MACHINE = "ProviderQuotaRouter";

    @Test
    void capturesAndReplaysPortableEvidence() throws Throwable {
        List<Map<String, Object>> script = List.of(
                Map.of("environment", true, "action", request("fill_account", atom("first"))),
                Map.of("action", request("route", atom("t3"))),
                Map.of("action", request("fallback", atom("t2"), atom("first"))));
        Map<String, Object> actual = capture(ProviderQuotaRouterTest.portabilityBinding(true), script);

        String output = System.getenv("SAUL_ROUTER_CAPTURE_OUTPUT");
        Map<String, Object> expected = actual;
        if (output == null) {
            byte[] fixture = resource("router_observations.json");
            String text = new String(fixture, StandardCharsets.UTF_8);
            assertFalse(text.contains("dev.saul4j"));
            assertFalse(text.contains("java.lang"));
            assertFalse(text.contains("Exception"));
            expected = object(JsonCodec.parse(fixture));
            assertEquals(expected, actual);
        }

        replayCaptured(expected, false);
        replayCaptured(expected, true);
        if (output != null) Files.write(Path.of(output), JsonCodec.write(actual));
    }

    @Test
    void typedWorldReadsAreLiveAndScopedToEachReplay() throws Throwable {
        withReplay((backend, left, identity) -> withReplay((rightBackend, right, rightIdentity) -> {
            assertEquals(identity, rightIdentity);
            initializeFromCapture(backend, left);
            initializeFromCapture(rightBackend, right);

            AtomicInteger reads = new AtomicInteger();
            AtomicInteger closes = new AtomicInteger();
            World retained;
            try (SaulReplayScope leftScope = new SaulReplayScope(field -> {
                reads.incrementAndGet();
                return ok(backend.replayWorldRead(left, bytes(field))).get("value");
            }); SaulReplayScope rightScope = new SaulReplayScope(
                    field -> ok(rightBackend.replayWorldRead(right, bytes(field))).get("value"))) {
                ProviderQuotaRouterAdapter.Context leftContext = ProviderQuotaRouterAdapter.context(leftScope);
                leftContext.register(closes::incrementAndGet);
                retained = leftContext.world();
                World other = ProviderQuotaRouterAdapter.context(rightScope).world();

                Map<Topic, BigInteger> before = retained.firstTtl();
                assertEquals(1, reads.get());
                assertEquals(BigInteger.valueOf(7), before.get(Topic.T1));
                assertThrows(UnsupportedOperationException.class, () -> before.put(Topic.T1, BigInteger.ZERO));

                byte[] advance = JsonCodec.write(request("advance_day"));
                for (int day = 0; day < 6; day++) ok(backend.replayApplyEnvironment(left, advance));
                assertEquals(BigInteger.ONE, retained.firstTtl().get(Topic.T1));
                ok(backend.replayApplyEnvironment(left, advance));
                assertEquals(BigInteger.ZERO, retained.firstTtl().get(Topic.T1));
                assertEquals(BigInteger.valueOf(7), other.firstTtl().get(Topic.T1));
                assertEquals(BigInteger.valueOf(7), before.get(Topic.T1));

                ok(backend.replayApplyEnvironment(left, JsonCodec.write(request("revoke", atom("first")))));
                assertFalse(retained.firstOwned());
                assertTrue(other.firstOwned());
            }
            assertEquals(1, closes.get());
            assertThrows(IllegalStateException.class, retained::firstTtl);
            return null;
        }));
    }

    @Test
    void typedEffectDecodesLiveRepliesAndPreservesReplayErrors() throws Throwable {
        withReplay((backend, replay, identity) -> {
            byte[] unchanged = initializeFromCapture(backend, replay);
            AtomicInteger calls = new AtomicInteger();
            Effects retained;
            try (SaulReplayScope scope = new SaulReplayScope(field -> null, (name, args) -> {
                calls.incrementAndGet();
                Map<String, Object> reply = object(JsonCodec.parse(
                        backend.replayCallEffect(replay, JsonCodec.write(request(name, args)))));
                if (!Boolean.TRUE.equals(reply.get("ok"))) {
                    throw new SaulVerificationException((String) reply.get("error"));
                }
                return reply.get("result");
            })) {
                retained = ProviderQuotaRouterAdapter.context(scope).effects();
                SaulVerificationException outsideAction = assertThrows(SaulVerificationException.class,
                        () -> retained.providerQuery(Account.FIRST, Topic.T1));
                assertEquals("InvalidReplayOrder", outsideAction.getMessage());

                byte[] zeroCost = JsonCodec.write(request("fallback", atom("t1"), atom("first")));
                ok(backend.replayBeginAction(replay, zeroCost));
                ResultNatSymbol.Ok accepted = (ResultNatSymbol.Ok) retained.providerQuery(Account.FIRST, Topic.T1);
                assertEquals(BigInteger.ZERO, accepted.value());
                Map<String, Object> matched = ok(backend.replayFinishAction(replay, unchanged));
                assertEquals("matched", matched.get("kind"));
                assertEquals(1, ((List<?>) matched.get("effects")).size());

                ok(backend.replayApplyEnvironment(replay, JsonCodec.write(request("fill_account", atom("first")))));
                byte[] overQuota = JsonCodec.write(request("fallback", atom("t3"), atom("first")));
                ok(backend.replayBeginAction(replay, overQuota));
                ResultNatSymbol.Err rejected = (ResultNatSymbol.Err) retained.providerQuery(Account.FIRST, Topic.T3);
                assertEquals("out_of_quota", rejected.error());
                Object state = object(JsonCodec.parse(unchanged)).get("state");
                byte[] rejection = JsonCodec.write(Map.of("status", "rejected", "reason", "out_of_quota", "state", state));
                Map<String, Object> quota = ok(backend.replayFinishAction(replay, rejection));
                assertEquals("matched", quota.get("kind"));
                assertEquals(1, ((List<?>) quota.get("effects")).size());

                ok(backend.replayBeginAction(replay, zeroCost));
                Map<String, Object> missing = ok(backend.replayFinishAction(replay, unchanged));
                assertEquals("effect_missing", missing.get("kind"));
                SaulViolation.Identity discrepancy = SaulViolation.Identity.fromVerdict(MACHINE, missing, null);
                assertTrue(ProviderQuotaRouterAdapter.Selectors.Effects.providerQuery().test(discrepancy));
                assertTrue(ProviderQuotaRouterAdapter.Selectors.Actions.onFallback().test(discrepancy));
                assertFalse(ProviderQuotaRouterAdapter.Selectors.Actions.onRoute().test(discrepancy));
            }
            assertThrows(IllegalStateException.class, () -> retained.providerQuery(Account.FIRST, Topic.T1));
            assertEquals(3, calls.get());
            return null;
        });
    }

    private static byte[] initializeFromCapture(NativeBackend backend, long replay) throws Exception {
        Map<String, Object> capture = object(JsonCodec.parse(resource("router_observations.json")));
        Map<String, Object> init = object(capture.get("init"));
        ok(backend.replayBeginInit(replay, JsonCodec.write(init.get("args"))));
        byte[] observation = JsonCodec.write(init.get("observation"));
        assertEquals("matched", ok(backend.replayFinishInit(replay, observation)).get("kind"));
        return observation;
    }

    private static Map<String, Object> capture(ReplayBinding binding, List<Map<String, Object>> script) throws Throwable {
        return withReplay((backend, replay, identity) -> {
            List<Map<String, Object>> observedEffects = new ArrayList<>();
            try (SaulReplayScope scope = new SaulReplayScope(
                    field -> ok(backend.replayWorldRead(replay, bytes(field))).get("value"),
                    (name, args) -> {
                        byte[] request = JsonCodec.write(request(name, args));
                        Object result = ok(backend.replayCallEffect(replay, request)).get("result");
                        Object sentArgs = object(JsonCodec.parse(request)).get("args");
                        observedEffects.add(Map.of("name", name, "args", sentArgs, "result", result));
                        return result;
                    })) {
                List<?> initArgs = List.of();
                List<String> fields = new ArrayList<>();
                Map<String, Object> started = ok(backend.replayBeginInit(replay, JsonCodec.write(initArgs)));
                for (Object field : (List<?>) started.get("state_fields")) fields.add((String) field);
                StepResult initialized = binding.initialize(initArgs, scope);
                assertTrue(initialized.isAccepted());
                byte[] initObservation = binding.observation(initialized, null, fields);
                Map<String, Object> initVerdict = project(ok(backend.replayFinishInit(replay, initObservation)));
                assertEquals("matched", initVerdict.get("kind"));

                Object subject = initialized.getState();
                List<Object> steps = new ArrayList<>();
                for (Map<String, Object> input : script) {
                    Map<String, Object> action = object(input.get("action"));
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("step", steps.size() + 1L);
                    entry.put("action", action);
                    steps.add(entry);
                    if (Boolean.TRUE.equals(input.get("environment"))) {
                        entry.put("environment", true);
                        entry.put("verdict", ok(backend.replayApplyEnvironment(replay, JsonCodec.write(action))));
                        continue;
                    }
                    observedEffects.clear();
                    ok(backend.replayBeginAction(replay, JsonCodec.write(action)));
                    String name = (String) action.get("name");
                    List<?> arguments = (List<?>) action.get("args");
                    StepResult result = binding.step(subject, name, arguments);
                    byte[] observation = binding.observation(result, subject, fields);
                    Map<String, Object> decoded = object(JsonCodec.parse(observation));
                    Map<String, Object> verdict = ok(backend.replayFinishAction(replay, observation));
                    if (!observedEffects.isEmpty()) {
                        assertEquals(observedEffects, verdict.get("effects"));
                        entry.put("effects", List.copyOf(observedEffects));
                    }
                    entry.put("observation", decoded);
                    entry.put("verdict", project(verdict));
                    if ("route".equals(name)) {
                        String topic = (String) object(arguments.get(0)).get("$variant");
                        Object choice = object(object(decoded.get("state")).get("primary")).get(topic);
                        assertNotNull(choice);
                        entry.put("observed_choice", choice);
                    }
                    if (!"matched".equals(verdict.get("kind"))) break;
                    if (result.isAccepted()) subject = result.getState();
                }
                assertEquals(script.size(), steps.size());
                Map<String, Object> terminal = object(object(steps.get(steps.size() - 1)).get("verdict"));
                assertEquals("field_mismatch", terminal.get("kind"));
                assertEquals(List.of("primary", "t2"), terminal.get("field_path"));
                return Map.of("version", 1L, "machine", MACHINE, "contract_id", identity,
                        "init", Map.of("args", initArgs, "observation", JsonCodec.parse(initObservation),
                                "verdict", initVerdict),
                        "steps", steps);
            }
        });
    }

    private static void replayCaptured(Map<String, Object> fixture, boolean repair) throws Throwable {
        withReplay((backend, replay, identity) -> {
            assertEquals(identity, fixture.get("contract_id"));
            Map<String, Object> init = object(fixture.get("init"));
            ok(backend.replayBeginInit(replay, JsonCodec.write(init.get("args"))));
            assertEquals(init.get("verdict"), project(ok(backend.replayFinishInit(replay,
                    JsonCodec.write(init.get("observation"))))));
            List<?> steps = (List<?>) fixture.get("steps");
            for (int index = 0; index < steps.size(); ++index) {
                Map<String, Object> step = object(steps.get(index));
                assertEquals(index + 1L, step.get("step"));
                byte[] action = JsonCodec.write(step.get("action"));
                if (Boolean.TRUE.equals(step.get("environment"))) {
                    assertEquals(step.get("verdict"), ok(backend.replayApplyEnvironment(replay, action)));
                    continue;
                }
                ok(backend.replayBeginAction(replay, action));
                for (Object value : (List<?>) step.getOrDefault("effects", List.of())) {
                    Map<String, Object> effect = object(value);
                    byte[] request = JsonCodec.write(Map.of("name", effect.get("name"), "args", effect.get("args")));
                    assertEquals(effect.get("result"), ok(backend.replayCallEffect(replay, request)).get("result"));
                }
                Map<String, Object> observation = object(JsonCodec.parse(JsonCodec.write(step.get("observation"))));
                Map<String, Object> expected = object(step.get("verdict"));
                if (repair && index + 1 == steps.size()) {
                    repairField(observation, expected);
                    Map<String, Object> repaired = new LinkedHashMap<>(expected);
                    repaired.put("kind", "matched");
                    repaired.put("field_path", List.of());
                    repaired.put("expected", null);
                    repaired.put("actual", null);
                    expected = repaired;
                }
                assertEquals(expected, project(ok(backend.replayFinishAction(replay, JsonCodec.write(observation)))));
            }
            return null;
        });
    }

    private static void repairField(Map<String, Object> observation, Map<String, Object> verdict) {
        List<?> path = (List<?>) verdict.get("field_path");
        Map<String, Object> parent = object(observation.get("state"));
        for (int i = 0; i + 1 < path.size(); ++i) parent = object(parent.get(path.get(i)));
        String field = (String) path.get(path.size() - 1);
        assertEquals(verdict.get("actual"), parent.get(field));
        parent.put(field, verdict.get("expected"));
    }

    private static <T> T withReplay(ReplayWork<T> work) throws Throwable {
        NativeBackend backend = NativeLoader.load();
        String lawsName = "ProviderQuotaRouter.laws.saul";
        String proofName = "ProviderQuotaRouter.proof.saul";
        long bundle = backend.bundleCompile(bytes(lawsName), resource(lawsName), bytes(proofName), resource(proofName));
        assertTrue(bundle != 0);
        try {
            ok(backend.bundleVerify(bundle));
            long coverage = backend.coverageStart(bundle, bytes(MACHINE));
            assertTrue(coverage != 0);
            String identity;
            try {
                identity = (String) ok(backend.coverageReportRequired(coverage, bytes("[]"))).get("contract_id");
            } finally {
                backend.coverageFree(coverage);
            }
            long replay = backend.replayStart(bundle, bytes(MACHINE));
            assertTrue(replay != 0);
            try {
                return work.run(backend, replay, identity);
            } finally {
                backend.replayFree(replay);
            }
        } finally {
            backend.bundleFree(bundle);
        }
    }

    private static Map<String, Object> request(String name, Object... args) {
        return Map.of("name", name, "args", List.of(args));
    }

    private static Map<String, Object> atom(String name) {
        return Map.of("$variant", name, "$args", List.of());
    }

    private static Map<String, Object> project(Map<String, Object> verdict) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : List.of("ok", "kind", "action", "field_path", "expected", "actual")) {
            assertTrue(verdict.containsKey(key), () -> "Missing verdict field " + key);
            result.put(key, verdict.get(key));
        }
        return result;
    }

    private static Map<String, Object> ok(byte[] reply) {
        Map<String, Object> decoded = object(JsonCodec.parse(reply));
        assertEquals(true, decoded.get("ok"), () -> JsonCodec.writeString(decoded));
        return decoded;
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream stream = PortableRouterReplayTest.class.getResourceAsStream("/contracts/" + name)) {
            assertNotNull(stream);
            return stream.readAllBytes();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map<?, ?>);
        return (Map<String, Object>) value;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    private interface ReplayWork<T> {
        T run(NativeBackend backend, long replay, String identity) throws Throwable;
    }
}
