package dev.saul4j.gradle;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.quality.Checkstyle;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.testing.jacoco.tasks.JacocoReport;

final class GeneratedAnalysis {
    private GeneratedAnalysis() {}

    static void configure(Project project, Provider<Directory> sources, Provider<Boolean> enabled) {
        Provider<Directory> classes = project.getTasks().named("compileTestJava", JavaCompile.class)
                .flatMap(JavaCompile::getDestinationDirectory);
        project.getPluginManager().withPlugin("checkstyle", plugin ->
                project.getTasks().withType(Checkstyle.class).configureEach(task ->
                        task.exclude(element -> enabled.get() && inside(element.getFile(), sources) != null)));
        project.getPluginManager().withPlugin("jacoco", plugin ->
                project.afterEvaluate(evaluated ->
                        evaluated.getTasks().withType(JacocoReport.class).configureEach(task -> {
                            filterReportInput(evaluated, task.getClassDirectories(), sources, classes, enabled);
                            filterReportInput(evaluated, task.getAdditionalClassDirs(), sources, classes, enabled);
                        })));
        project.getPlugins().withId("com.github.spotbugs", plugin ->
                configureSpotBugs(project, plugin.getClass().getClassLoader(), sources, classes, enabled));
    }

    private static void filterReportInput(Project project, ConfigurableFileCollection input,
                                          Provider<Directory> sources, Provider<Directory> classes,
                                          Provider<Boolean> enabled) {
        if (!enabled.get()) return;
        FileCollection original = project.files(new ArrayList<>(input.getFrom()));
        input.setFrom(original.getAsFileTree().filter(file -> !generatedClass(file, sources, classes)));
    }

    private static void configureSpotBugs(Project project, ClassLoader loader, Provider<Directory> sources,
                                          Provider<Directory> classes, Provider<Boolean> enabled) {
        try {
            Class<? extends Task> type = Class.forName("com.github.spotbugs.snom.SpotBugsTask", false, loader)
                    .asSubclass(Task.class);
            Method getClasses = type.getMethod("getClasses");
            Method setClasses = type.getMethod("setClasses", FileCollection.class);
            project.afterEvaluate(evaluated -> evaluated.getTasks().withType(type).configureEach(task -> {
                if (!enabled.get()) return;
                try {
                    FileCollection original = (FileCollection) getClasses.invoke(task);
                    setClasses.invoke(task, original.getAsFileTree().filter(file -> !generatedClass(file, sources, classes)));
                } catch (ReflectiveOperationException failure) {
                    throw new GradleException("Cannot configure the SpotBugs class inputs", failure);
                }
            }));
        } catch (ReflectiveOperationException failure) {
            throw new GradleException("Cannot locate the SpotBugs class input API", failure);
        }
    }

    private static boolean generatedClass(File file, Provider<Directory> sources, Provider<Directory> classes) {
        Path relative = inside(file, classes);
        if (relative == null) return false;
        String name = relative.getFileName().toString();
        if (!name.endsWith(".class")) return false;
        int nested = name.indexOf('$');
        String sourceName = name.substring(0, nested < 0 ? name.length() - ".class".length() : nested) + ".java";
        return sources.get().file(relative.resolveSibling(sourceName).toString()).getAsFile().isFile();
    }

    private static Path inside(File file, Provider<Directory> root) {
        Path directory = root.get().getAsFile().toPath();
        Path path = file.toPath();
        return path.startsWith(directory) && !path.equals(directory) ? directory.relativize(path) : null;
    }
}
