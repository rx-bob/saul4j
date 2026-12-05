package dev.saul4j.internal.verify;

import dev.saul4j.internal.JniBackend;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class ObligationExportTest {
    @Test
    void accountExpressionsMatchNativeTransitions() throws IOException {
        for (NativeBackend backend : backends()) {
            byte[] machine = bytes("Account");
            long bundle = bundle(backend, "Account");
            try {
                Map<String, Object> model = ObligationExport.load(backend, bundle, machine);
                byte[] exported = backend.machineExportObligations(bundle, machine, ObligationExport.VERSION);
                assertArrayEquals(exported, backend.machineExportObligations(bundle, machine, ObligationExport.VERSION));
                var evaluator = new Evaluator(object(model.get("functions")));
                for (int initial = 0; initial <= 4; initial++) {
                    for (int minimum = 0; minimum <= 4; minimum++) {
                        List<BigInteger> args = List.of(nat(initial), nat(minimum));
                        Object expected = JsonCodec.parse(backend.machineInit(bundle, machine, JsonCodec.write(args)));
                        assertEquals(expected, wireOutcome(evaluator.apply(object(model.get("init")), args)));
                        for (boolean frozen : List.of(false, true)) {
                            Map<String, Object> state = Map.of("balance", args.get(0),
                                    "min_balance", args.get(1), "frozen", frozen);
                            var invariants = objects(model.get("invariants"));
                            assertEquals(1, invariants.size());
                            assertEquals(initial >= minimum, evaluator.apply(invariants.getFirst(), List.of(state)));
                            for (var action : objects(model.get("actions"))) {
                                if (action.get("name").equals("freeze")) {
                                    compareAction(backend, bundle, machine, evaluator, model, state, action, List.of());
                                } else {
                                    for (int amount = 0; amount <= 4; amount++) {
                                        compareAction(backend, bundle, machine, evaluator, model, state, action,
                                                List.of(nat(amount)));
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                backend.bundleFree(bundle);
            }
        }
    }

    @Test
    void declaredRejectedSuccessorAndNaturalSubtractionMatchNative() {
        for (NativeBackend backend : backends()) {
            byte[] machine = bytes("Quota");
            long bundle = backend.bundleCompile(bytes("Quota.saul"), bytes("""
                    machine Quota
                      field balance: Nat
                      init(initial: Nat)
                      action decrease(amount: Nat)
                    end
                    implement Quota
                      def init(initial: Nat) : StepResult(Quota)
                        StepResult.accepted(Quota.new(balance: initial))
                      end
                      on decrease(amount: Nat) do
                        reject :decreased, self.with(balance: self.balance - amount)
                      end
                    end
                    """), null, null);
            assertNotEquals(0, bundle);
            try {
                var model = ObligationExport.load(backend, bundle, machine);
                var evaluator = new Evaluator(object(model.get("functions")));
                var action = objects(model.get("actions")).getFirst();
                for (int balance = 0; balance <= 3; balance++) {
                    for (int amount = 0; amount <= 3; amount++) {
                        compareAction(backend, bundle, machine, evaluator, model, Map.of("balance", nat(balance)),
                                action, List.of(nat(amount)));
                    }
                }
            } finally {
                backend.bundleFree(bundle);
            }
        }
    }

    @Test
    void exportRejectsUnverifiedBundlesUnsupportedEffectsAndIncompatibleVersions() throws IOException {
        for (NativeBackend backend : backends()) {
            byte[] machine = bytes("Account");
            long unverified = backend.bundleCompile(bytes("Account.laws.saul"), resource("Account", "laws"),
                    null, null);
            assertNotEquals(0, unverified);
            try {
                var failure = assertThrows(IllegalArgumentException.class,
                        () -> ObligationExport.load(backend, unverified, machine));
                assertEquals("UnverifiedBundle", failure.getMessage());
            } finally {
                backend.bundleFree(unverified);
            }
            long account = bundle(backend, "Account");
            try {
                var failure = assertThrows(IllegalArgumentException.class, () -> ObligationExport.parse(
                        backend.machineExportObligations(account, machine, ObligationExport.VERSION + 1)));
                assertEquals("UnsupportedObligationVersion", failure.getMessage());
                assertThrows(IllegalArgumentException.class,
                        () -> ObligationExport.parse(bytes("{\"ok\":true,\"version\":2}")));
            } finally {
                backend.bundleFree(account);
            }
            long effects = backend.bundleCompile(bytes("Monitored.laws.saul"), bytes("""
                    machine Monitored
                      field index: Bool
                      world ttl: Nat
                      init()
                      action route(account: Nat)
                      monitor route requires provider_query
                      effect provider_query(account: Nat): Bool
                    end
                    """), bytes("Monitored.proof.saul"), bytes("""
                    require "LAWS"
                    implement Monitored
                      def init() : StepResult(Monitored)
                        StepResult.accepted(Monitored.new(index: true))
                      end
                      on route(account: Nat) do
                        expect provider_query(account)
                        self
                      end
                    end
                    implement MonitoredWorld
                      def init() : StepResult(MonitoredWorld)
                        StepResult.accepted(MonitoredWorld.new(ttl: 7))
                      end
                      def provider_query(self, account: Nat) : MonitoredWorld_provider_query_Effect
                        MonitoredWorld_provider_query_Effect.new(world: self, result: true)
                      end
                    end
                    """));
            assertNotEquals(0, effects);
            try {
                var failure = assertThrows(IllegalArgumentException.class,
                        () -> ObligationExport.load(backend, effects, bytes("Monitored")));
                assertEquals("UnsupportedObligation expect_effect at Monitored.proof.saul:7:5", failure.getMessage());
            } finally {
                backend.bundleFree(effects);
            }
        }
    }

    private static void compareAction(NativeBackend backend, long bundle, byte[] machine, Evaluator evaluator,
                                      Map<String, Object> model, Map<String, Object> state,
                                      Map<String, Object> action, List<BigInteger> args) {
        Object expected = JsonCodec.parse(backend.machineStep(bundle, machine, JsonCodec.write(state),
                JsonCodec.write(Map.of("name", action.get("name"), "args", args))));
        Object translated = evaluator.apply(object(model.get("step")),
                List.of(state, new Variant((String) action.get("constructor"), List.copyOf(args))));
        assertEquals(expected, wireOutcome(translated),
                () -> state + " " + action.get("name") + args);
    }

    private static Object wireOutcome(Object value) {
        Variant outcome = (Variant) value;
        Map<String, Object> wire = new LinkedHashMap<>();
        switch (outcome.name) {
            case "StepResult.accepted" -> {
                wire.put("status", "accepted");
                wire.put("state", outcome.args.getFirst());
            }
            case "StepResult.rejected" -> {
                wire.put("status", "rejected");
                wire.put("reason", outcome.args.getFirst());
                if (outcome.args.size() == 2) wire.put("state", outcome.args.get(1));
            }
            default -> throw new AssertionError(outcome);
        }
        return JsonCodec.parse(JsonCodec.write(wire));
    }

    private static List<NativeBackend> backends() {
        NativeBackend automatic = NativeLoader.load();
        return automatic instanceof JniBackend ? List.of(automatic) : List.of(automatic, new JniBackend());
    }

    private static long bundle(NativeBackend backend, String machine) throws IOException {
        long bundle = backend.bundleCompile(bytes(machine + ".laws.saul"), resource(machine, "laws"),
                bytes(machine + ".proof.saul"), resource(machine, "proof"));
        assertNotEquals(0, bundle);
        return bundle;
    }

    private static byte[] resource(String machine, String role) throws IOException {
        try (InputStream input = ObligationExportTest.class.getResourceAsStream("/contracts/" + machine + "." + role + ".saul")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static BigInteger nat(int value) {
        return BigInteger.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> objects(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private record Variant(String name, List<Object> args) {}

    /** Independent interpreter for the nodes exercised by the differential fixtures. */
    private static final class Evaluator {
        private final Map<String, Object> functions;

        Evaluator(Map<String, Object> functions) {
            this.functions = functions;
        }

        Object apply(Map<String, Object> function, List<?> args) {
            var params = objects(function.get("params"));
            var scope = new HashMap<String, Object>();
            assertEquals(params.size(), args.size());
            for (int i = 0; i < args.size(); i++) scope.put((String) params.get(i).get("name"), args.get(i));
            return evaluate(object(function.get("body")), scope);
        }

        private Object evaluate(Map<String, Object> expr, Map<String, Object> scope) {
            String name = (String) expr.get("name");
            return switch ((String) expr.get("op")) {
                case "var" -> scope.get(name);
                case "nat", "int" -> new BigInteger((String) expr.get("value"));
                case "bool", "symbol" -> expr.get("value");
                case "not" -> !(boolean) evaluate(object(expr.get("value")), scope);
                case "field" -> object(evaluate(object(expr.get("base")), scope)).get(name);
                case "with", "record" -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    if (expr.containsKey("base")) result.putAll(object(evaluate(object(expr.get("base")), scope)));
                    for (var field : object(expr.get("fields")).entrySet()) {
                        result.put(field.getKey(), evaluate(object(field.getValue()), scope));
                    }
                    yield result;
                }
                case "construct" -> new Variant(name, arguments(expr, scope));
                case "if" -> {
                    boolean condition = (boolean) evaluate(object(expr.get("condition")), scope);
                    yield evaluate(object(expr.get(condition ? "then" : "else")), scope);
                }
                case "match" -> match(expr, scope);
                case "call" -> call(name, arguments(expr, scope));
                default -> throw new AssertionError(expr);
            };
        }

        private List<Object> arguments(Map<String, Object> expr, Map<String, Object> scope) {
            return objects(expr.get("args")).stream().map(arg -> evaluate(arg, scope)).toList();
        }

        private Object match(Map<String, Object> expr, Map<String, Object> scope) {
            Variant subject = (Variant) evaluate(object(expr.get("value")), scope);
            for (var arm : objects(expr.get("arms"))) {
                var pattern = object(arm.get("pattern"));
                assertEquals("construct", pattern.get("op"));
                if (!subject.name.equals(pattern.get("name"))) continue;
                var bindings = new HashMap<>(scope);
                var args = objects(pattern.get("args"));
                for (int i = 0; i < args.size(); i++) {
                    assertEquals("bind", args.get(i).get("op"));
                    bindings.put((String) args.get(i).get("name"), subject.args.get(i));
                }
                return evaluate(object(arm.get("body")), bindings);
            }
            throw new AssertionError("Missing action arm for " + subject);
        }

        private Object call(String name, List<Object> args) {
            return switch (name) {
                case "Bool.not" -> !(boolean) args.getFirst();
                case "Nat.>" -> number(args, 0).compareTo(number(args, 1)) > 0;
                case "Nat.>=" -> number(args, 0).compareTo(number(args, 1)) >= 0;
                case "Nat.+" -> number(args, 0).add(number(args, 1));
                case "Nat.-" -> number(args, 0).subtract(number(args, 1)).max(BigInteger.ZERO);
                case "$reject_with_successor" -> new Variant("StepResult.rejected", args);
                default -> apply(object(functions.get(name)), args);
            };
        }

        private static BigInteger number(List<Object> args, int index) {
            return (BigInteger) args.get(index);
        }
    }
}
