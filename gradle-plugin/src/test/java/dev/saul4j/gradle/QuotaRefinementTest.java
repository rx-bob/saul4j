package dev.saul4j.gradle;

import dev.saul4j.internal.JsonCodec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class QuotaRefinementTest {
    @TempDir Path project;

    @Test
    void bothEnginesCheckTheSameQuotaAndReproduceEachReachableFault() throws IOException {
        Path source = prepareExample();
        String correct = Files.readString(source);
        List<Map<?, ?>> baseline = verdicts(run(true));
        assertEquals(2, baseline.size());
        Map<?, ?> finite = engine(baseline, "finite");
        Map<?, ?> symbolic = engine(baseline, "symbolic");
        for (Map<?, ?> verdict : List.of(finite, symbolic)) {
            assertEquals("verified", verdict.get("status"), verdict.toString());
            assertEquals("class", verdict.get("scope"));
        }
        assertEquals(true, finite.get("frontier_closed"));
        assertEquals(3L, object(finite.get("counts")).get("initializations"));
        List<?> obligations = (List<?>) symbolic.get("obligations");
        assertEquals(2, obligations.size());
        Map<?, ?> constructor = object(obligations.get(0));
        Map<?, ?> take = object(obligations.get(1));
        assertEquals("constructor", constructor.get("scope"));
        assertEquals("method", take.get("scope"));
        assertEquals("take", take.get("action"));
        assertEquals("verified", constructor.get("status"));
        assertEquals("verified", take.get("status"));
        var finiteDomains = object(finite.get("domains"));
        Map<?, ?> finiteInitial = object(object(finiteDomains.get("")).get("initial"));
        Map<?, ?> symbolicInitial = object(object(constructor.get("domains")).get("initial"));
        assertEquals(finiteInitial.get("enumerated"), symbolicInitial.get("representable"));
        assertEquals(Map.of("minimum", 0L, "maximum", 2L), symbolicInitial.get("representable"));
        assertEquals(true, finiteInitial.get("completeModelDomain"));
        assertEquals(true, symbolicInitial.get("completeModelDomain"));
        assertEquals(finiteDomains.get("take"), take.get("domains"));

        Path saved = project.resolve("init-witness.json");
        List<String> mutants = List.of(
                correct.replace("remaining = initial;", "remaining = 0;"),
                correct.replace("remaining == 0", "remaining <= 1"),
                correct.replace("declined = true;", "declined = false;"));
        for (int fault = 0; fault < mutants.size(); fault++) {
            assertNotEquals(correct, mutants.get(fault));
            Files.writeString(source, mutants.get(fault));
            List<Map<?, ?>> verdicts = verdicts(run(false));
            Map<?, ?> finiteFault = engine(verdicts, "finite");
            Map<?, ?> symbolicFault = engine(verdicts, "symbolic");
            assertEquals("mismatch", finiteFault.get("status"), finiteFault.toString());
            assertEquals("counterexample", symbolicFault.get("status"), symbolicFault.toString());
            assertEquals(fault == 1 ? "status_mismatch" : "field_mismatch",
                    object(finiteFault.get("verdict")).get("kind"));
            Map<?, ?> reachable = confirmedEvidence(finiteFault, "reachable_trace");
            List<?> steps = (List<?>) object(reachable.get("trace")).get("steps");
            assertEquals(fault == 0 ? 0 : 1, steps.size());
            if (!steps.isEmpty()) assertEquals("take", object(object(steps.get(0)).get("action")).get("name"));

            List<Map<?, ?>> witnesses = new ArrayList<>();
            collectEvidence(symbolicFault, witnesses);
            assertEquals(1, witnesses.size(), symbolicFault.toString());
            Map<?, ?> obligation = witnesses.get(0);
            assertEquals(fault == 0 ? "constructor" : "method", obligation.get("scope"));
            assertEquals(fault == 1 ? "status" : "state", obligation.get("difference"));
            confirmedEvidence(obligation, fault == 0 ? "reachable_trace" : "assumed_state");

            if (fault == 0) {
                Files.copy(reports().resolve((String) finiteFault.get("evidence")), saved);
                Map<?, ?> replayed = binding(run(false, "-PsaulReplay=init-witness.json"));
                assertEquals("confirmed", object(replayed.get("stored_replay")).get("status"), replayed.toString());
            }
        }

        Files.writeString(source, correct);
        Map<?, ?> stale = binding(run(false, "-PsaulReplay=init-witness.json"));
        Map<?, ?> replay = object(stale.get("stored_replay"));
        assertEquals("unconfirmed", replay.get("status"), stale.toString());
        assertTrue(replay.get("detail").toString().contains("bytecode"), replay.toString());
        assertTrue(((List<?>) stale.get("verdicts")).stream().map(QuotaRefinementTest::object)
                .allMatch(verdict -> "verified".equals(verdict.get("status"))));
    }

    @Test
    void invariantAdmissibleUnreachableStateSeparatesTheTwoProofScopes() throws IOException {
        Path source = prepareExample();
        String text = Files.readString(source);
        Files.writeString(source, text.replace("if (remaining == 0)", "if (declined && remaining > 0) return false;\n        if (remaining == 0)"));
        List<Map<?, ?>> verdicts = verdicts(run(false));
        Map<?, ?> finite = engine(verdicts, "finite"), symbolic = engine(verdicts, "symbolic");
        assertEquals("verified", finite.get("status"));
        assertEquals("counterexample", symbolic.get("status"));
        List<Map<?, ?>> witnesses = new ArrayList<>();
        collectEvidence(symbolic, witnesses);
        assertEquals(1, witnesses.size());
        Map<?, ?> obligation = witnesses.get(0);
        assertEquals("method", obligation.get("scope"));
        assertEquals("take", obligation.get("action"));
        assertEquals("status", obligation.get("difference"));
        Map<?, ?> witness = confirmedEvidence(obligation, "assumed_state");
        Map<?, ?> state = object(witness.get("pre_state"));
        assertEquals(Map.of("type", "boolean", "value", true), state.get("example.Quota.declined"));
        Map<?, ?> remaining = object(state.get("example.Quota.remaining"));
        assertEquals("int", remaining.get("type"));
        assertTrue(List.of(1L, 2L).contains(remaining.get("value")), remaining.toString());
    }

    private Map<?, ?> confirmedEvidence(Map<?, ?> verdict, String kind) throws IOException {
        assertEquals("confirmed", verdict.get("replay_status"), verdict.toString());
        Path file = reports().resolve((String) verdict.get("evidence"));
        Map<?, ?> evidence = object(JsonCodec.parse(Files.readAllBytes(file)));
        assertEquals(kind, evidence.get("kind"), evidence.toString());
        return evidence;
    }

    private Path prepareExample() throws IOException {
        Files.writeString(project.resolve("settings.gradle"), "rootProject.name = 'quota-consumer'\n");
        for (String file : List.of("build.gradle", "contracts/Quota.laws.saul", "src/test/java/example/Quota.java")) {
            Path target = project.resolve(file);
            Files.createDirectories(target.getParent());
            try (InputStream bytes = getClass().getResourceAsStream("/quota-consumer/" + file)) {
                assertNotNull(bytes, file);
                Files.copy(bytes, target);
            }
        }
        return project.resolve("src/test/java/example/Quota.java");
    }

    private Map<?, ?> run(boolean success, String... options) throws IOException {
        List<String> args = new ArrayList<>(List.of("saulVerify", "--offline"));
        args.addAll(List.of(options));
        GradleRunner runner = GradleRunner.create().withProjectDir(project.toFile()).withArguments(args).withPluginClasspath();
        if (success) runner.build(); else runner.buildAndFail();
        return object(JsonCodec.parse(Files.readAllBytes(reports().resolve("report.json"))));
    }

    private Path reports() { return project.resolve("build/reports/saul/verification"); }
    private static Map<?, ?> object(Object value) { return (Map<?, ?>) value; }
    private static Map<?, ?> binding(Map<?, ?> report) { return object(((List<?>) report.get("bindings")).get(0)); }
    private static List<Map<?, ?>> verdicts(Map<?, ?> report) {
        List<Map<?, ?>> result = new ArrayList<>();
        for (Object value : (List<?>) binding(report).get("verdicts")) result.add(object(value));
        return result;
    }
    private static Map<?, ?> engine(List<Map<?, ?>> verdicts, String name) {
        return verdicts.stream().filter(v -> name.equals(v.get("engine"))).findFirst().orElseThrow();
    }
    private static void collectEvidence(Map<?, ?> result, List<Map<?, ?>> witnesses) {
        if (result.containsKey("evidence")) witnesses.add(result);
        if (result.get("obligations") instanceof List<?>) {
            for (Object obligation : (List<?>) result.get("obligations")) collectEvidence(object(obligation), witnesses);
        }
    }
}
