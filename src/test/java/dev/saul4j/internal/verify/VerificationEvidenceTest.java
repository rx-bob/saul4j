package dev.saul4j.internal.verify;

import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class VerificationEvidenceTest {
    @Test
    void reproducesSymbolicWithdrawalAndRejectsClaimsThatCannotBeConfirmed(@TempDir Path root) throws IOException {
        try (var faulty = account(SymbolicVerifierTest.ExactMinimumBug.class);
             var corrected = account(SymbolicVerifierTest.Account.class)) {
            var failure = new SymbolicVerifier(faulty, solver(), 10_000).method("withdraw");
            assertEquals(SymbolicVerifier.Status.COUNTEREXAMPLE, failure.status(), failure::detail);
            String minimumField = ExecutionProfile.fieldId(faulty.subject().projectedFields().get("min_balance"));
            Object minimum = failure.preState().get(minimumField);
            // Set the final minimum via construction and restore every mutable field to the solver values.
            var evidence = VerificationEvidence.assumed(faulty, failure, List.of(minimum, minimum));
            assertEquals("assumed_state", evidence.get("kind"));
            assertFalse(evidence.containsKey("trace"));

            Path file = root.resolve("withdraw.json");
            VerificationEvidence.write(file, evidence);
            var replay = VerificationEvidence.replaySymbolic(file, faulty);
            assertEquals(VerificationEvidence.Status.CONFIRMED, replay.status, replay.detail);
            assertEquals("accepted", replay.expected.get("status"));
            assertEquals("insufficient_funds", replay.actual.get("reason"));

            var stale = VerificationEvidence.replaySymbolic(file, corrected);
            assertEquals(VerificationEvidence.Status.UNCONFIRMED, stale.status, stale.detail);
            assertTrue(stale.detail.contains("bytecode"));
            var domain = VerificationEvidence.replay(file, faulty, Map.of("different", "domain"));
            assertEquals(VerificationEvidence.Status.UNCONFIRMED, domain.status, domain.detail);

            var inconsistent = new LinkedHashMap<>(evidence);
            inconsistent.put("predicted_model", Map.of("status", "rejected", "reason", "wrong_prediction"));
            VerificationEvidence.write(file, inconsistent);
            replay = VerificationEvidence.replaySymbolic(file, faulty);
            assertEquals(VerificationEvidence.Status.INCONSISTENT, replay.status, replay.detail);

            var finalField = new LinkedHashMap<>(evidence);
            @SuppressWarnings("unchecked")
            var state = new LinkedHashMap<>((Map<String, Object>) evidence.get("pre_state"));
            state.put(minimumField, Map.of("type", "long", "value", contradict(minimum)));
            finalField.put("pre_state", state);
            VerificationEvidence.write(file, finalField);
            replay = VerificationEvidence.replaySymbolic(file, faulty);
            assertEquals(VerificationEvidence.Status.UNCONFIRMED, replay.status);
            assertTrue(replay.detail.contains("cannot restore final field"), replay.detail);

            state.put(minimumField, Map.of("type", "long", "value", java.math.BigInteger.ONE.shiftLeft(64)));
            VerificationEvidence.write(file, finalField);
            assertEquals(VerificationEvidence.Status.UNCONFIRMED, VerificationEvidence.replaySymbolic(file, faulty).status);
        }
    }

    private static int contradict(Object integer) {
        return InputDomain.exactInteger(integer).signum() == 0 ? 1 : 0;
    }

    private static String solver() throws IOException {
        String executable = System.getProperty("saul4j.test.solver", "z3");
        Process process;
        try {
            process = new ProcessBuilder(executable, "-version").start();
        } catch (IOException unavailable) {
            Assumptions.assumeTrue(false, "Z3 " + Smt.VERSION + " is unavailable");
            throw unavailable;
        }
        String version = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Assumptions.assumeTrue(version.startsWith("Z3 version " + Smt.VERSION + " "), version);
        return executable;
    }

    private static TransitionOracle account(Class<?> subject) throws IOException {
        return new TransitionOracle(NativeLoader.load(), "Account.laws.saul", resource("laws"),
                "Account.proof.saul", resource("proof"), "Account", subject, SymbolicVerifierTest.AccountMapping.class);
    }

    private static byte[] resource(String role) throws IOException {
        try (InputStream input = VerificationEvidenceTest.class.getResourceAsStream("/contracts/Account." + role + ".saul")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }
}
