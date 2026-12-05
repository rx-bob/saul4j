package dev.saul4j.gradle;

import dev.saul4j.internal.JsonCodec;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class SaulVerificationPluginTest {
    @TempDir Path project;

    @Test
    void missingSolverPreservesFiniteClosure() throws IOException {
        setup();
        write("build.gradle", baseBuild() + """
                saul.verifications.create('retry') {
                    contract.set('Retry')
                    subjectClass.set('RetrySubjects$Stable')
                    engine.set('both')
                    solver.set(layout.projectDirectory.file('absent-z3').asFile.absolutePath)
                }
                """);
        var build = run().buildAndFail();
        assertTrue(Files.isRegularFile(reports().resolve("report.json")), build.getOutput());
        Map<?, ?> binding = binding("retry");
        var finite = verdict(binding, "finite");
        assertEquals("verified", finite.get("status"));
        assertEquals(true, finite.get("frontier_closed"));
        var symbolic = verdict(binding, "symbolic");
        assertEquals("solver_failure", symbolic.get("status"));
        assertTrue(symbolic.get("detail").toString().contains("absent-z3"));
    }

    @Test
    void usesConfiguredTestLauncherWithoutRunningTests() throws IOException {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        setup();
        String actualJava = Path.of(System.getProperty("java.home"), "bin", "java").toString().replace("'", "'\\''");
        write("observed-java", "#!/bin/sh\nprintf used > \"$(dirname \"$0\")/launcher-marker\"\nexec '" + actualJava + "' \"$@\"\n");
        assertTrue(project.resolve("observed-java").toFile().setExecutable(true));
        write("build.gradle", baseBuild() + """
                def originalLauncher = javaToolchains.launcherFor(java.toolchain)
                def wrapped = layout.projectDirectory.file('observed-java')
                tasks.named('test', Test) {
                    javaLauncher.set(providers.provider {
                        [getMetadata: { originalLauncher.get().metadata },
                            getExecutablePath: { wrapped }] as org.gradle.jvm.toolchain.JavaLauncher
                    })
                    doFirst { throw new GradleException('saulVerify must not run the test task') }
                }
                saul.verifications.create('retry') {
                    contract.set('Retry')
                    subjectClass.set('RetrySubjects$Stable')
                    engine.set('finite')
                }
                """);
        var build = run().build();
        assertNull(build.task(":test"));
        assertEquals("used", Files.readString(project.resolve("launcher-marker")));
        assertEquals("verified", verdict(binding("retry"), "finite").get("status"));
    }

    @Test
    void restrictedClosureRequiresAnExplicitBoundedClaim() throws IOException {
        setup();
        write("specs/models/Bounded.laws.saul", """
                machine Bounded
                  field ready: Bool
                  init(ready: Bool)
                  action set(ready: Bool)
                end
                implement Bounded
                  def init(ready: Bool): StepResult(Bounded)
                    StepResult.accepted(Bounded.new(ready: ready))
                  end
                  on set(ready: Bool) do
                    self.with(ready: ready)
                  end
                end
                """);
        write("src/test/java/BoundedSubject.java", """
                import dev.saul4j.SaulInit;
                public final class BoundedSubject {
                    private boolean ready;
                    @SaulInit BoundedSubject(boolean ready) { this.ready = ready; }
                    public void set(boolean ready) { this.ready = ready; }
                }
                """);
        write("build.gradle", baseBuild() + """
                saul.verifications.create('bounded') {
                    contract.set('Bounded')
                    subjectClass.set('BoundedSubject')
                    engine.set('finite')
                    restrictions.put('set.ready', 'true')
                    bounded.set(providers.gradleProperty('allowBounded').isPresent())
                }
                """);
        run().buildAndFail();
        var denied = verdict(binding("bounded"), "finite");
        assertEquals("bounded", denied.get("status"));
        assertEquals(false, denied.get("passed"));
        assertEquals(true, denied.get("frontier_closed"));

        run("-PallowBounded").build();
        var allowed = verdict(binding("bounded"), "finite");
        assertEquals("bounded", allowed.get("status"));
        assertEquals(true, allowed.get("passed"));
        assertEquals(denied.get("domains"), allowed.get("domains"));
    }

    @Test
    void oneConsumerTaskReproducesReachableRetryAndAssumedWithdrawal() throws Exception {
        Assumptions.assumeTrue(hasSupportedSolver(), "Z3 5.4.1 required to reproduce symbolic counterexample");
        setup();
        copy("Account.laws.saul");
        copy("Account.proof.saul");
        write("src/test/java/Withdrawal.java", """
                import dev.saul4j.*;
                @SaulContract(rejections = {
                    @SaulContract.Rejection(exception = IllegalArgumentException.class, reason = "below_minimum"),
                    @SaulContract.Rejection(action = "withdraw", exception = IllegalArgumentException.class,
                        reason = "insufficient_funds"),
                    @SaulContract.Rejection(action = "withdraw", exception = IllegalStateException.class,
                        reason = "account_frozen")
                })
                public final class Withdrawal {
                    private long balance;
                    private long minBalance;
                    private boolean frozen;
                    @SaulInit Withdrawal(long initial, long minimum) {
                        if (initial < minimum) throw new IllegalArgumentException();
                        balance = initial;
                        minBalance = minimum;
                    }
                    public void deposit(long amount) { balance += amount; }
                    public void withdraw(long amount) {
                        if (frozen) throw new IllegalStateException();
                        if (balance - minBalance <= amount) throw new IllegalArgumentException();
                        balance -= amount;
                    }
                    public void freeze() { frozen = true; }
                }
                """);
        write("build.gradle", baseBuild() + """
                saul.verifications {
                    create('retry') {
                        contract.set('Retry')
                        subjectClass.set('RetrySubjects$Broken')
                        engine.set('finite')
                    }
                    create('withdrawal') {
                        contract.set('Account')
                        subjectClass.set('Withdrawal')
                        engine.set('symbolic')
                        method.set('withdraw')
                    }
                }
                """);
        var build = run().buildAndFail();
        assertTrue(Files.isRegularFile(reports().resolve("report.json")), build.getOutput());
        Map<?, ?> retry = verdict(binding("retry"), "finite");
        assertEquals("mismatch", retry.get("status"));
        assertEquals("confirmed", retry.get("replay_status"));
        Map<?, ?> trace = object(evidence(retry).get("trace"));
        assertEquals(3, ((List<?>) trace.get("steps")).size());
        Map<?, ?> withdrawal = verdict(binding("withdrawal"), "symbolic");
        assertEquals("counterexample", withdrawal.get("status"), withdrawal::toString);
        assertEquals("method", withdrawal.get("scope"));
        assertEquals("confirmed", withdrawal.get("replay_status"), withdrawal::toString);
        Map<?, ?> assumed = evidence(withdrawal);
        assertEquals("assumed_state", assumed.get("kind"));
        assertEquals("withdraw", object(assumed.get("action")).get("name"));
        Map<?, ?> state = object(assumed.get("pre_state"));
        Number balance = (Number) object(state.get("Withdrawal.balance")).get("value");
        Number minimum = (Number) object(state.get("Withdrawal.minBalance")).get("value");
        Number amount = (Number) ((List<?>) object(assumed.get("action")).get("args")).get(0);
        assertEquals(amount.longValue(), balance.longValue() - minimum.longValue());
    }

    private void setup() throws IOException {
        write("settings.gradle", "rootProject.name = 'verification-consumer'");
        write("specs/models/Retry.laws.saul", """
                machine Retry
                  field ready: Bool
                  init()
                  action retry()
                end
                implement Retry
                  def init(): StepResult(Retry)
                    StepResult.accepted(Retry.new(ready: true))
                  end
                  on retry() do
                    reject :denied
                  end
                end
                """);
        write("src/test/java/RetrySubjects.java", """
                import dev.saul4j.*;
                public final class RetrySubjects {
                    @SaulContract(rejections = @SaulContract.Rejection(action = "retry", reason = "denied",
                        source = SaulContract.RejectionSource.FALSE_RETURN))
                    public static final class Stable {
                        private boolean ready;
                        private int retries;
                        @SaulInit Stable() { ready = true; }
                        @SaulAction(rejectOnFalse = true)
                        public boolean retry() {
                            if (retries == 2) retries = 0;
                            else retries++;
                            return false;
                        }
                    }
                    @SaulContract(rejections = @SaulContract.Rejection(action = "retry", reason = "denied",
                        source = SaulContract.RejectionSource.FALSE_RETURN))
                    public static final class Broken {
                        private boolean ready;
                        private int retries;
                        @SaulInit Broken() { ready = true; }
                        @SaulAction(rejectOnFalse = true)
                        public boolean retry() {
                            if (retries == 2) ready = false;
                            else retries++;
                            return false;
                        }
                    }
                }
                """);
    }

    private static String baseBuild() {
        return """
                plugins { id 'dev.saul4j' }
                saul.resourceRoot.set(layout.projectDirectory.dir('specs'))
                """;
    }

    private void copy(String file) throws IOException {
        try (var source = getClass().getResourceAsStream("/contracts/" + file)) {
            Files.copy(source, project.resolve("specs/models").resolve(file));
        }
    }

    private static boolean hasSupportedSolver() throws IOException, InterruptedException {
        Process solver;
        try {
            solver = new ProcessBuilder("z3", "-version").start();
        } catch (IOException absent) {
            return false;
        }
        try (var output = solver.getInputStream()) {
            return solver.waitFor() == 0 && new String(output.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .startsWith("Z3 version 5.4.1 ");
        }
    }

    private GradleRunner run(String... arguments) {
        List<String> options = new ArrayList<>(List.of("saulVerify", "--offline"));
        options.addAll(List.of(arguments));
        return GradleRunner.create().withProjectDir(project.toFile()).withArguments(options).withPluginClasspath();
    }

    private Map<?, ?> binding(String name) throws IOException {
        Map<?, ?> report = object(JsonCodec.parse(Files.readAllBytes(reports().resolve("report.json"))));
        return ((List<?>) report.get("bindings")).stream().map(SaulVerificationPluginTest::object)
                .filter(row -> name.equals(row.get("name"))).findFirst().orElseThrow();
    }

    private static Map<?, ?> verdict(Map<?, ?> binding, String engine) {
        return ((List<?>) binding.get("verdicts")).stream().map(SaulVerificationPluginTest::object)
                .filter(row -> engine.equals(row.get("engine"))).findFirst().orElseThrow();
    }

    private Map<?, ?> evidence(Map<?, ?> verdict) throws IOException {
        return object(JsonCodec.parse(Files.readAllBytes(reports().resolve((String) verdict.get("evidence")))));
    }

    private Path reports() {
        return project.resolve("build/reports/saul/verification");
    }

    private static Map<?, ?> object(Object value) { return (Map<?, ?>) value; }

    private void write(String file, String source) throws IOException {
        Path path = project.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, source);
    }
}
