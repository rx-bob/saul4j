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
            Map<?, ?> verdict = exercise(automatic);
            if (Runtime.version().feature() >= 22) {
                System.setProperty("saul4j.backend", "jni");
                NativeBackend jni = NativeLoader.load();
                assertEquals("JniBackend", jni.getClass().getSimpleName());
                assertEquals(verdict, exercise(jni));
            }
        } finally {
            if (previous == null) System.clearProperty("saul4j.backend");
            else System.setProperty("saul4j.backend", previous);
        }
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
