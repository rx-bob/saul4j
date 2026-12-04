package dev.saul4j;

import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
            exercise(automatic);
            if (Runtime.version().feature() >= 22) {
                System.setProperty("saul4j.backend", "jni");
                NativeBackend jni = NativeLoader.load();
                assertEquals("JniBackend", jni.getClass().getSimpleName());
                exercise(jni);
            }
        } finally {
            if (previous == null) System.clearProperty("saul4j.backend");
            else System.setProperty("saul4j.backend", previous);
        }
    }

    private static void exercise(NativeBackend backend) throws IOException {
        byte[] machine = bytes("Account");
        long bundle = backend.bundleCompile(bytes("Account.laws.saul"), contract("laws"),
                bytes("Account.proof.saul"), contract("proof"));
        assertNotEquals(0, bundle);
        try {
            String verification = text(backend.bundleVerify(bundle));
            assertTrue(verification.contains("\"ok\":true"), verification);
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
        } finally {
            backend.bundleFree(bundle);
        }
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
