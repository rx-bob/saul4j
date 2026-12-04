package dev.saul4j.gradle;

import dev.saul4j.codegen.ContractGenerator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.junit.jupiter.api.Assertions.*;

final class SaulPluginTest {
    private static final String BUILD = """
            plugins { id 'dev.saul4j' }
            """;
    private static final String STANDALONE = """
            machine Standalone
              field count: Nat
              init()
              action increment()
            end

            implement Standalone
              def init() : StepResult(Standalone)
                StepResult.accepted(Standalone.new(count: 0))
              end
              on increment() do
                self.with(count: self.count + 1)
              end
            end
            """;

    @TempDir Path project;

    @Test
    void conventionalAccountCompilesAndRunsLikeDirectCli() throws Exception {
        Path laws = copyAccount(project, "laws");
        Path proof = copyAccount(project, "proof");
        copyResource("AccountFixture.java", project.resolve("src/test/java/AccountFixture.java"));
        write("settings.gradle", "rootProject.name = 'account-consumer'");
        write("build.gradle", BUILD + """
                repositories { mavenCentral() }
                dependencies {
                    testImplementation 'org.junit.jupiter:junit-jupiter:5.13.4'
                    testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.13.4'
                }
                tasks.compileTestJava { options.release = 11 }
                tasks.test {
                    useJUnitPlatform()
                    jvmArgs '--enable-native-access=ALL-UNNAMED'
                }
                """);

        BuildResult result = gradle("test").build();
        assertEquals(SUCCESS, result.task(":generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, result.task(":compileTestJava").getOutcome());
        assertEquals(SUCCESS, result.task(":test").getOutcome());
        assertTrue(Files.readString(project.resolve("build/test-results/test/TEST-AccountFixture.xml"))
                .contains("generatedAdapterVerifies"));

        Path direct = project.resolve("direct");
        ContractGenerator.main(new String[]{"--laws", laws.toString(), "--proof", proof.toString(),
                "--machine", "Account", "--package", "dev.saul4j.generated", "--output", direct.toString()});
        Path source = Path.of("dev/saul4j/generated/AccountAdapter.java");
        assertEquals(-1L, Files.mismatch(direct.resolve(source),
                project.resolve("build/generated/saul/test").resolve(source)));
    }

    @Test
    void explicitLawsOnlyMachineAndPackageCompile() throws IOException {
        write("settings.gradle", "rootProject.name = 'explicit-consumer'");
        write("specs/custom.saul", STANDALONE
                + STANDALONE.replace("Standalone", "Other").replace("increment", "increase"));
        write("build.gradle", BUILD + """
                saul {
                    resourceRoot.set(layout.projectDirectory.dir('specs'))
                    packageName.set('example.adapters')
                    contracts {
                        create('alias') {
                            laws.set(layout.projectDirectory.file('specs/custom.saul'))
                            machine.set('Standalone')
                        }
                        create('other') {
                            laws.set(layout.projectDirectory.file('specs/custom.saul'))
                            machine.set('Other')
                            packageName.set('example.other')
                        }
                    }
                }
                """);
        write("src/test/java/UsesAdapters.java", """
                class UsesAdapters {
                    example.adapters.StandaloneAdapter<Void> first;
                    example.other.OtherAdapter<Void> second;
                }
                """);

        assertEquals(SUCCESS, gradle("testClasses").build().task(":compileTestJava").getOutcome());
        assertTrue(Files.isRegularFile(project.resolve("build/resources/test/custom.saul")));
    }

    @Test
    void reportsDuplicateOutputAndIsolatesModules() throws IOException {
        write("settings.gradle", "rootProject.name = 'modules'\ninclude 'first', 'second'");
        for (String module : new String[]{"first", "second"}) {
            write(module + "/build.gradle", BUILD);
            write(module + "/src/test/resources/Standalone.laws.saul", STANDALONE);
        }
        BuildResult result = gradle(":first:generateSaulAdapters", ":second:generateSaulAdapters").build();
        assertEquals(SUCCESS, result.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, result.task(":second:generateSaulAdapters").getOutcome());

        write("first/src/test/resources/duplicate/Standalone.laws.saul", STANDALONE);
        String output = gradle(":first:generateSaulAdapters").buildAndFail().getOutput();
        assertTrue(output.contains("Duplicate Saul adapter dev/saul4j/generated/StandaloneAdapter.java"), output);
        assertTrue(output.contains("resources/Standalone.laws.saul"), output);
        assertTrue(output.contains("duplicate/Standalone.laws.saul"), output);
    }

    @Test
    void reportsMissingProofAndNativeVerificationDiagnostics() throws IOException {
        write("settings.gradle", "rootProject.name = 'invalid-consumer'");
        write("specs/broken.laws.saul", STANDALONE.replace("count: 0", "count: true"));
        write("build.gradle", BUILD + """
                saul.contracts.create('Standalone') {
                    laws.set(layout.projectDirectory.file('specs/broken.laws.saul'))
                    proof.set(layout.projectDirectory.file('specs/missing.proof.saul'))
                }
                """);
        String missing = gradle("generateSaulAdapters").buildAndFail().getOutput();
        assertTrue(missing.contains("proof file does not exist"), missing);
        assertTrue(missing.contains("missing.proof.saul"), missing);

        write("build.gradle", BUILD + """
                saul.contracts.create('Standalone') {
                    laws.set(layout.projectDirectory.file('specs/broken.laws.saul'))
                }
                """);
        String invalid = gradle("generateSaulAdapters").buildAndFail().getOutput();
        assertTrue(invalid.contains("contract verification failed"), invalid);
        assertTrue(invalid.contains("broken.laws.saul"), invalid);
        assertTrue(invalid.contains("expression has type 'Bool', expected 'Nat'"), invalid);
    }

    private GradleRunner gradle(String... args) {
        return GradleRunner.create().withProjectDir(project.toFile()).withArguments(args).withPluginClasspath();
    }

    private Path copyAccount(Path root, String role) throws IOException {
        String name = "Account." + role + ".saul";
        Path target = root.resolve("src/test/resources/contracts").resolve(name);
        copyResource("contracts/" + name, target);
        return target;
    }

    private static void copyResource(String name, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (InputStream input = SaulPluginTest.class.getResourceAsStream("/" + name)) {
            assertNotNull(input);
            Files.copy(input, target);
        }
    }

    private void write(String name, String content) throws IOException {
        Path target = project.resolve(name);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
