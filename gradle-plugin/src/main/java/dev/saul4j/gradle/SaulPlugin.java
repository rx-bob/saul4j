package dev.saul4j.gradle;

import dev.saul4j.codegen.ContractGenerator;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.Directory;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;
import org.gradle.language.jvm.tasks.ProcessResources;

public final class SaulPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(JavaPlugin.class);
        SaulExtension extension = project.getExtensions().create("saul", SaulExtension.class);
        Directory projectDirectory = project.getLayout().getProjectDirectory();
        Directory conventionalResources = projectDirectory.dir("src/test/resources");
        extension.getResourceRoot().convention(conventionalResources);
        extension.getPackageName().convention("dev.saul4j.generated");
        extension.getNumericMode().convention("big-integer");
        extension.getExcludeGeneratedFromAnalysis().convention(true);

        File runtime;
        try {
            runtime = new File(ContractGenerator.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException failure) {
            throw new GradleException("Cannot locate packaged Saul generator", failure);
        }

        TaskProvider<GenerateAdapters> generation = project.getTasks().register(
                "generateSaulAdapters", GenerateAdapters.class, task -> {
                    task.setGroup("saul");
                    task.setDescription("Generate verified Saul adapters for the test source set.");
                    task.getGeneratorClasspath().from(runtime);
                    task.getResourceRoot().set(extension.getResourceRoot());
                    task.getPackageName().set(extension.getPackageName());
                    task.getNumericMode().set(extension.getNumericMode());
                    task.getContracts().set(project.provider(() -> extension.getContracts().stream()
                            .map(GenerateAdapters.Declaration::new).toList()));
                    task.getOutputDirectory().set(project.getLayout().getBuildDirectory().dir("generated/saul/test"));
                });

        SourceSetContainer sourceSets = project.getExtensions().getByType(SourceSetContainer.class);
        sourceSets.named("test", test -> {
            project.getTasks().register("saulVerify", VerifyImplementations.class, task -> {
                task.setGroup("verification");
                task.setDescription("Check compiled Java subjects against their verified Saul contracts.");
                task.dependsOn(test.getClassesTaskName());
                task.getRuntimeClasspath().from(test.getRuntimeClasspath(), runtime);
                task.getJavaLauncher().set(project.getTasks().named(JavaPlugin.TEST_TASK_NAME, Test.class)
                        .flatMap(Test::getJavaLauncher));
                task.getDeclarations().set(generation.map(generator ->
                        VerifyImplementations.requests(extension, generator.getResolvedContracts())));
                task.getReportDirectory().set(project.getLayout().getBuildDirectory().dir("reports/saul/verification"));
            });
            test.getJava().srcDir(generation.flatMap(GenerateAdapters::getOutputDirectory));
            project.getTasks().named(test.getProcessResourcesTaskName(), ProcessResources.class).configure(task -> {
                // Overlapping roots can contain the same files but copy them under different names.
                task.getInputs().property("saulResourceRoot", extension.getResourceRoot().map(root ->
                        resourceMapping(projectDirectory.getAsFile().toPath(), root.getAsFile().toPath())));
                    task.from(extension.getResourceRoot().map(root ->
                        root.getAsFile().equals(conventionalResources.getAsFile()) ? List.of() : List.of(root)));
            });
        });
        project.getDependencies().add("testImplementation", project.files(runtime));
        GeneratedAnalysis.configure(project, generation.flatMap(GenerateAdapters::getOutputDirectory),
                extension.getExcludeGeneratedFromAnalysis());
    }

    private static String resourceMapping(Path project, Path root) {
        return project.getRoot().equals(root.getRoot()) ? project.relativize(root).toString() : root.toString();
    }
}
