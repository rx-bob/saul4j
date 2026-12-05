package dev.saul4j;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class NativeBackendTest {
    @Test
    void selectsBackendAndRunsContract() throws IOException {
        String previous = System.getProperty("saul4j.backend");
        try {
            System.clearProperty("saul4j.backend");
            NativeBackend automatic = NativeLoader.load();
            assertEquals(Runtime.version().feature() >= 22 ? "PanamaBackend" : "JniBackend",
                    automatic.getClass().getSimpleName());
            exerciseFrontier(automatic);
            exerciseModel(automatic);
            Map<?, ?> verdict = exercise(automatic);
            if (Runtime.version().feature() >= 22) {
                System.setProperty("saul4j.backend", "jni");
                NativeBackend jni = NativeLoader.load();
                assertEquals("JniBackend", jni.getClass().getSimpleName());
                exerciseFrontier(jni);
                exerciseModel(jni);
                assertEquals(verdict, exercise(jni));
            }
        } finally {
            if (previous == null) System.clearProperty("saul4j.backend");
            else System.setProperty("saul4j.backend", previous);
        }
    }

    private static void exerciseModel(NativeBackend backend) {
        Map<String, Object> left = Map.of("sort", "int", "term", "a");
        Map<String, Object> right = Map.of("sort", "int", "term", "b");
        Map<?, ?> expression = result(backend.modelRender(JsonCodec.write(Map.of(
                "dialect", "smt", "op", "Nat.-", "args", List.of(left, right)))));
        assertEquals("int", expression.get("sort"));
        assertEquals("(ite (< a b) 0 (- a b))", expression.get("term"));
        Map<?, ?> invalid = result(backend.modelRender(JsonCodec.write(Map.of(
                "dialect", "smt", "op", "Nat.-", "args", List.of(left, Map.of("sort", "bool", "term", "p"))))));
        assertEquals(false, invalid.get("ok"));
        assertEquals("InvalidModelSort", invalid.get("error"));
    }

    private static void exerciseFrontier(NativeBackend backend) {
        long frontier = backend.frontierStart(2, 3);
        assertNotEquals(0, frontier);
        try {
            assertTrue(backend.frontierReserve(frontier, 2));
            assertFalse(backend.frontierReserve(frontier, 2));
            assertTrue(backend.frontierReserve(frontier, 1));
            Map<?, ?> first = result(backend.frontierVisit(frontier, -1, bytes("[0]"), bytes("m"), bytes("h")));
            assertEquals("inserted", first.get("kind"));
            long root = ((Number) first.get("id")).longValue();
            assertEquals("duplicate", result(backend.frontierVisit(frontier, -1, bytes("[1]"), bytes("m"), bytes("h"))).get("kind"));
            assertEquals(root, backend.frontierNext(frontier));
            Map<?, ?> child = result(backend.frontierVisit(frontier, root, bytes("{\"name\":\"take\",\"args\":[]}"), bytes("m"), bytes("h2")));
            assertEquals("inserted", child.get("kind"));
            long id = ((Number) child.get("id")).longValue();
            assertEquals(List.of(List.of(0L), Map.of("name", "take", "args", List.of())),
                    JsonCodec.parse(backend.frontierPath(frontier, id)));
            assertEquals(false, result(backend.frontierVisit(frontier, id, bytes("{}"), bytes("new"), bytes("new"))).get("ok"));
            assertEquals("limit", result(backend.frontierVisit(frontier, root, bytes("{}"), bytes("new"), bytes("new"))).get("kind"));
            assertEquals(id, backend.frontierNext(frontier));
            assertEquals(-1, backend.frontierNext(frontier));
        } finally { backend.frontierFree(frontier); }
        // Freeing an unfinished session must not affect another session.
        long cancelled = backend.frontierStart(1, 1);
        assertNotEquals(0, cancelled);
        backend.frontierFree(cancelled);
        long tuples = backend.finiteTuplesStart(bytes("[{\"type\":\"int\",\"min\":\"9223372036854775808\",\"max\":\"9223372036854775809\"},{\"type\":\"bool\",\"min\":false,\"max\":true}]"));
        assertNotEquals(0, tuples);
        try {
            Map<?, ?> one = result(backend.finiteTuplesNext(tuples));
            assertEquals(false, one.get("done"));
            assertEquals(List.of(new java.math.BigInteger("9223372036854775808"), false), one.get("values"));
            assertEquals(List.of(new java.math.BigInteger("9223372036854775808"), true), result(backend.finiteTuplesNext(tuples)).get("values"));
        } finally { backend.finiteTuplesFree(tuples); }
    }

    private static Map<?, ?> exercise(NativeBackend backend) throws IOException {
        byte[] machine = bytes("Account");
        long bundle = backend.bundleCompile(bytes("Account.laws.saul"), contract("laws"),
                bytes("Account.proof.saul"), contract("proof"));
        assertNotEquals(0, bundle);
        try {
            String verification = text(backend.bundleVerify(bundle));
            assertTrue(verification.contains("\"ok\":true"), verification);
            Map<?, ?> description = result(backend.machineDescribe(bundle, machine));
            assertEquals(true, description.get("ok"));
            assertEquals("Account", description.get("machine"));
            assertEquals(false, description.get("has_choice"));
            assertEquals(Map.of("major", 1L, "minor", 7L), description.get("schema_version"));
            String init = text(backend.machineInit(bundle, machine, bytes("[100,20]")));
            assertTrue(init.contains("\"balance\":100"), init);
            String step = text(backend.machineStep(bundle, machine,
                    bytes("{\"balance\":100,\"min_balance\":20,\"frozen\":false}"),
                    bytes("{\"name\":\"withdraw\",\"args\":[80]}")));
            assertTrue(step.contains("\"balance\":20"), step);
            byte[] generated = backend.machineGenerateTraces(bundle, machine, 42, 4, 8);
            assertArrayEquals(generated, backend.machineGenerateTraces(bundle, machine, 42, 4, 8));
            assertTrue(text(generated).contains("\"traces\""), text(generated));
            String invalid = text(backend.machineInit(bundle, machine, bytes("[invalid]")));
            assertTrue(invalid.contains("\"error\"") || invalid.contains("\"ok\":false"), invalid);

            byte[] failing = bytes("{\"init_args\":[100,20],\"init_result\":" + init
                    + ",\"steps\":[{\"action\":{\"name\":\"withdraw\",\"args\":[80]},\"expected\":" + step + "}]}");
            long shrinker = backend.shrinkerStart(bundle, machine, failing);
            assertNotEquals(0, shrinker);
            try {
                for (int attempt = 0;; attempt++) {
                    assertTrue(attempt < 256, "shrinker did not converge");
                    byte[] candidate = backend.shrinkerNext(shrinker);
                    if (candidate.length == 0) break;
                    backend.shrinkerReport(shrinker, false);
                }
                assertTrue(text(backend.shrinkerBest(shrinker)).contains("\"withdraw\""));
            } finally {
                backend.shrinkerFree(shrinker);
            }
            return exerciseReplay(backend, bundle, machine);
        } finally {
            backend.bundleFree(bundle);
        }
    }

    private static Map<?, ?> exerciseReplay(NativeBackend backend, long bundle, byte[] machine) {
        long replay = backend.replayStart(bundle, machine);
        assertNotEquals(0, replay);
        Map<?, ?> mismatch;
        byte[] initArgs = bytes("[100,20]");
        byte[] state = bytes("{\"status\":\"accepted\",\"state\":"
                + "{\"balance\":100,\"min_balance\":20,\"frozen\":false}}");
        try {
            Map<?, ?> begin = result(backend.replayBeginInit(replay, initArgs));
            assertEquals(true, begin.get("ok"));
            assertEquals(Set.of("balance", "min_balance", "frozen"),
                    Set.copyOf((List<?>) begin.get("state_fields")));
            assertEquals("matched", result(backend.replayFinishInit(replay, state)).get("kind"));
            assertEquals(true, result(backend.replayBeginAction(replay,
                    bytes("{\"name\":\"withdraw\",\"args\":[80]}"))).get("ok"));
            mismatch = result(backend.replayFinishAction(replay, bytes("{\"status\":\"accepted\",\"state\":"
                    + "{\"balance\":21,\"min_balance\":20,\"frozen\":false}}")));
            assertEquals(true, mismatch.get("ok"));
            assertEquals("field_mismatch", mismatch.get("kind"));
            assertEquals("withdraw", mismatch.get("action"));
            assertEquals(List.of("balance"), mismatch.get("field_path"));
            assertEquals(20L, mismatch.get("expected"));
            assertEquals(21L, mismatch.get("actual"));
        } finally {
            backend.replayFree(replay);
        }

        long next = backend.replayStart(bundle, machine);
        assertNotEquals(0, next);
        try {
            assertEquals(true, result(backend.replayBeginInit(next, bytes("[1,20]"))).get("ok"));
            Map<?, ?> unexpectedAcceptance = result(backend.replayFinishInit(next, state));
            assertEquals("status_mismatch", unexpectedAcceptance.get("kind"));
            assertEquals("rejected", unexpectedAcceptance.get("expected"));
            assertEquals("accepted", unexpectedAcceptance.get("actual"));
        } finally {
            backend.replayFree(next);
        }
        return mismatch;
    }

    private static Map<?, ?> result(byte[] data) {
        return (Map<?, ?>) JsonCodec.parse(data);
    }

    private static byte[] contract(String role) throws IOException {
        try (InputStream input = NativeBackendTest.class.getResourceAsStream("/contracts/Account." + role + ".saul")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
