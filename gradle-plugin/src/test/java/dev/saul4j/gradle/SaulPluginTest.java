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
import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assertions.*;

final class SaulPluginTest {
    private static final String BUILD = """
            plugins { id 'dev.saul4j' }
            """;
    private static final String JAVA_TEST = """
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
            """;
    private static final String GENERATOR_IDENTITY = """
            tasks.generateSaulAdapters { generatorClasspath.from(rootProject.file('generator-identity')) }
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
        write("build.gradle", BUILD + JAVA_TEST);

        BuildResult result = gradle("test").build();
        assertEquals(SUCCESS, result.task(":generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, result.task(":compileTestJava").getOutcome());
        assertEquals(SUCCESS, result.task(":test").getOutcome());
        assertTrue(Files.readString(project.resolve("build/test-results/test/TEST-AccountFixture.xml"))
                .contains("generatedAdapterVerifies"));

        Path direct = project.resolve("direct");
        ContractGenerator.main(new String[]{"--laws", laws.toString(), "--proof", proof.toString(),
                "--machine", "Account", "--package", "dev.saul4j.generated", "--output", direct.toString(),
                "--resource-root", project.resolve("src/test/resources").toString(), "--numeric-mode", "big-integer"});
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
    void cachesAcrossModulesAndRelocationAndRemovesDeletedAdapters() throws IOException {
        String initialSource = "type Topic\n  t1\n  t2\nend\n" + STANDALONE
                .replace("field count: Nat", "field count: Nat(0..30)\n  field topic: Topic")
                .replace("new(count: 0)", "new(count: 0, topic: Topic.t1)")
                .replace("count: self.count + 1", "count: 1");
        Path original = project.resolve("original");
        createModules(original, initialSource);
        String[] build = {"--build-cache", ":first:test", ":second:testClasses"};
        assertEquals(SUCCESS, gradle(original, build).build().task(":first:test").getOutcome());
        BuildResult unchanged = gradle(original, build).build();
        assertEquals(UP_TO_DATE, unchanged.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(UP_TO_DATE, unchanged.task(":second:generateSaulAdapters").getOutcome());

        String updated = initialSource.replace("t2", "t3");
        String contract = "second/src/test/resources/Standalone.laws.saul";
        write(original, contract, updated);
        BuildResult edited = gradle(original, build).build();
        assertEquals(UP_TO_DATE, edited.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, edited.task(":second:generateSaulAdapters").getOutcome());
        String generated = "second/build/generated/saul/test/dev/saul4j/generated/StandaloneAdapter.java";
        String baseline = Files.readString(original.resolve(generated));
        assertTrue(baseline.contains("T3"));

        Path moved = project.resolve("moved");
        createModules(moved, updated);
        BuildResult relocated = gradle(moved, build).build();
        assertEquals(FROM_CACHE, relocated.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(FROM_CACHE, relocated.task(":second:generateSaulAdapters").getOutcome());
        assertEquals(baseline, Files.readString(moved.resolve(generated)));

        Path secondBuild = moved.resolve("second/build.gradle");
        Files.writeString(secondBuild, BUILD + GENERATOR_IDENTITY + "saul.numericMode.set('compact')\n");
        BuildResult compact = gradle(moved, build).build();
        assertEquals(UP_TO_DATE, compact.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, compact.task(":second:generateSaulAdapters").getOutcome());
        assertTrue(Files.readString(moved.resolve(generated)).contains("int count()"));

        Files.writeString(moved.resolve("first/build.gradle"), BUILD + JAVA_TEST + """
                saul.resourceRoot.set(layout.projectDirectory.dir('src/test/resources/contracts'))
                """);
        BuildResult remapped = gradle(moved, build).build();
        assertEquals(SUCCESS, remapped.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(UP_TO_DATE, remapped.task(":second:generateSaulAdapters").getOutcome());
        String accountSource = "first/build/generated/saul/test/dev/saul4j/generated/AccountAdapter.java";
        assertTrue(Files.readString(moved.resolve(accountSource)).contains("\"Account.laws.saul\""));

        write(moved, "generator-identity/version.txt", "changed");
        BuildResult differentGenerator = gradle(moved, build).build();
        assertEquals(UP_TO_DATE, differentGenerator.task(":first:generateSaulAdapters").getOutcome());
        assertEquals(SUCCESS, differentGenerator.task(":second:generateSaulAdapters").getOutcome());

        Path classes = moved.resolve("second/build/classes/java/test/dev/saul4j/generated");
        assertTrue(Files.isRegularFile(classes.resolve("StandaloneAdapter.class")));
        assertTrue(Files.isRegularFile(classes.resolve("StandaloneAdapter$State.class")));
        String renamed = contract.replace("Standalone", "Replacement");
        write(moved, renamed, updated.replace("Standalone", "Replacement"));
        Files.delete(moved.resolve(contract));
        gradle(moved, build).build();
        assertFalse(Files.exists(moved.resolve(generated)));
        assertFalse(Files.exists(classes.resolve("StandaloneAdapter.class")));
        assertFalse(Files.exists(classes.resolve("StandaloneAdapter$State.class")));
        assertTrue(Files.isRegularFile(classes.resolve("ReplacementAdapter.class")));

        Files.delete(moved.resolve(renamed));
        gradle(moved, build).build();
        assertFalse(Files.exists(classes.resolve("ReplacementAdapter.class")));
        assertFalse(Files.exists(classes.resolve("ReplacementAdapter$State.class")));
    }

    private void createModules(Path root, String standalone) throws IOException {
        write(root, "settings.gradle", """
                rootProject.name = 'cache-consumer'
                include 'first', 'second'
                buildCache { local { directory = file('../cache') } }
                """);
        write(root, "first/build.gradle", BUILD + JAVA_TEST);
        write(root, "second/build.gradle", BUILD + GENERATOR_IDENTITY);
        write(root, "generator-identity/version.txt", "original");
        write(root, "second/src/test/resources/Standalone.laws.saul", standalone);
        copyAccount(root.resolve("first"), "laws");
        copyAccount(root.resolve("first"), "proof");
        copyResource("AccountFixture.java", root.resolve("first/src/test/java/AccountFixture.java"));
    }

    @Test
    void analysisToolsExcludeOnlyGeneratedInputsAndAllowOptingOut() throws IOException {
        write("settings.gradle", "rootProject.name = 'analysis-consumer'");
        copyAccount(project, "laws");
        copyAccount(project, "proof");
        Path handwritten = project.resolve("src/test/java/dev/saul4j/generated/AccountFixture.java");
        copyResource("AccountFixture.java", handwritten);
        Files.writeString(handwritten, "package dev.saul4j.generated;\n" + Files.readString(handwritten));
        write("config/checkstyle/checkstyle.xml", """
                <!DOCTYPE module PUBLIC "-//Checkstyle//DTD Checkstyle Configuration 1.3//EN"
                        "https://checkstyle.org/dtds/configuration_1_3.dtd">
                <module name="Checker"><module name="TreeWalker"/></module>
                """);
        write("build.gradle", """
                plugins {
                    id 'checkstyle'
                    id 'jacoco'
                    id 'com.github.spotbugs' version '6.4.4'
                    id 'dev.saul4j'
                }
                """ + JAVA_TEST + """
                spotbugs { ignoreFailures = true }
                tasks.spotbugsTest { classes = sourceSets.test.output.classesDirs }
                tasks.jacocoTestReport {
                    dependsOn tasks.test
                    classDirectories.setFrom(sourceSets.test.output.classesDirs)
                }
                def includeGenerated = providers.gradleProperty('includeGenerated').isPresent()
                saul.excludeGeneratedFromAnalysis.set(!includeGenerated)
                tasks.register('verifyAnalysis') {
                    dependsOn 'checkstyleTest', 'spotbugsTest', 'jacocoTestReport'
                    doLast {
                        def sources = tasks.checkstyleTest.source.files*.name as Set
                        assert sources.contains('AccountFixture.java')
                        assert sources.contains('AccountAdapter.java') == includeGenerated
                        [tasks.spotbugsTest.classes.files, tasks.jacocoTestReport.classDirectories.files].each { files ->
                            def classes = files.collectMany { f -> f.isDirectory() ? fileTree(f).files.toList() : [f] }
                                    .collect { it.name } as Set
                            assert classes.contains('AccountFixture.class')
                            assert classes.contains('AccountFixture$Account.class')
                            assert classes.contains('AccountAdapter.class') == includeGenerated
                            assert classes.contains('AccountAdapter$State.class') == includeGenerated
                        }
                    }
                }
                """);
        BuildResult filtered = gradle("verifyAnalysis").build();
        assertEquals(SUCCESS, filtered.task(":checkstyleTest").getOutcome());
        assertEquals(SUCCESS, filtered.task(":spotbugsTest").getOutcome());
        assertEquals(SUCCESS, filtered.task(":jacocoTestReport").getOutcome());
        assertEquals(SUCCESS, gradle("verifyAnalysis", "-PincludeGenerated").build()
                .task(":verifyAnalysis").getOutcome());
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
        return gradle(project, args);
    }

    private static GradleRunner gradle(Path root, String... args) {
        return GradleRunner.create().withProjectDir(root.toFile()).withArguments(args).withPluginClasspath();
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
        write(project, name, content);
    }

    private static void write(Path root, String name, String content) throws IOException {
        Path target = root.resolve(name);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
