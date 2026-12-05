package dev.saul4j.gradle;

import dev.saul4j.internal.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.process.ExecOperations;

/** Runs in a consumer JVM so subject and test-binding classes share a loader. */
public abstract class VerifyImplementations extends DefaultTask {
    public VerifyImplementations() {
        // An external solver may change in place between invocations.
        doNotTrackState("Verification includes live native and solver executions");
    }

    @Classpath public abstract ConfigurableFileCollection getRuntimeClasspath();
    @Input public abstract ListProperty<String> getDeclarations();
    @OutputDirectory public abstract DirectoryProperty getReportDirectory();
    @Nested public abstract Property<JavaLauncher> getJavaLauncher();
    @Inject protected abstract ExecOperations getExecOperations();

    static List<String> requests(SaulExtension extension, List<GenerateAdapters.Declaration> contracts) {
        List<String> result = new ArrayList<>();
        for (SaulExtension.Verification binding : extension.getVerifications()) {
            List<GenerateAdapters.Declaration> matches = contracts.stream()
                    .filter(c -> c.getName().equals(binding.getContract().get())).toList();
            if (matches.size() != 1) throw new GradleException("Expected one Saul contract named "
                    + binding.getContract().get() + " for verification " + binding.getName());
            GenerateAdapters.Declaration model = matches.get(0);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("name", binding.getName());
            request.put("machine", model.getMachine());
            request.put("laws", model.getLaws().getAbsolutePath());
            if (model.getProof() != null) request.put("proof", model.getProof().getAbsolutePath());
            request.put("subject", binding.getSubjectClass().get());
            request.put("binding", binding.getBindingClass().get());
            request.put("engine", binding.getEngine().get());
            if (binding.getMethod().isPresent()) request.put("method", binding.getMethod().get());
            request.put("solver", binding.getSolver().get());
            request.put("timeoutMillis", binding.getTimeoutMillis().get());
            request.put("maxStates", binding.getMaxStates().get());
            request.put("maxWork", binding.getMaxWork().get());
            request.put("bounded", binding.getBounded().get());
            request.put("restrictions", binding.getRestrictions().get());
            if (binding.getReplayFile().isPresent()) {
                request.put("replayFile", binding.getReplayFile().get().getAsFile().getAbsolutePath());
            }
            result.add(new String(JsonCodec.write(request), StandardCharsets.UTF_8));
        }
        return result;
    }

    @TaskAction public void verify() throws IOException {
        List<String> declarations = getDeclarations().get();
        if (declarations.isEmpty()) throw new GradleException("Configure a binding in saul.verifications");
        Path input = getTemporaryDir().toPath().resolve("bindings.json");
        Files.writeString(input, "[" + String.join(",\n", declarations) + "]");
        Path output = Files.createDirectories(getReportDirectory().get().getAsFile().toPath());
        Path report = output.resolve("report.json");
        Files.deleteIfExists(report);
        JavaLauncher launcher = getJavaLauncher().get();
        int result = getExecOperations().javaexec(spec -> {
            spec.setExecutable(launcher.getExecutablePath().getAsFile());
            spec.classpath(getRuntimeClasspath());
            spec.getMainClass().set("dev.saul4j.internal.verify.VerificationCommand");
            if (launcher.getMetadata().getLanguageVersion().asInt() >= 22) {
                spec.jvmArgs("--enable-native-access=ALL-UNNAMED");
            }
            spec.args(input.toString(), output.toString());
            spec.setIgnoreExitValue(true);
        }).getExitValue();
        if (result != 0) {
            String detail = Files.isRegularFile(report) ? "See " + report : "Verifier process exited with status " + result;
            throw new GradleException("Saul verification failed. " + detail);
        }
    }
}
