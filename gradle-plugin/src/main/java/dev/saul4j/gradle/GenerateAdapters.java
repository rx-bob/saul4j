package dev.saul4j.gradle;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.JavaVersion;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;

@CacheableTask
public abstract class GenerateAdapters extends DefaultTask {
    private static final String LAWS_SUFFIX = ".laws.saul";
    private static final String PROOF_SUFFIX = ".proof.saul";

    @Classpath public abstract ConfigurableFileCollection getGeneratorClasspath();
    @Internal public abstract DirectoryProperty getResourceRoot();
    @Input public abstract Property<String> getPackageName();
    @Input public abstract Property<String> getNumericMode();
    @Internal public abstract ListProperty<Declaration> getContracts();
    @OutputDirectory public abstract DirectoryProperty getOutputDirectory();

    @Inject protected abstract ExecOperations getExecOperations();
    @Inject protected abstract FileSystemOperations getFileOperations();

    @TaskAction
    public void generate() throws IOException {
        List<Declaration> declarations = getResolvedContracts();
        Path scratch = getTemporaryDir().toPath();
        getFileOperations().delete(spec -> spec.delete(scratch));
        Path combined = Files.createDirectories(scratch.resolve("combined"));
        Map<Path, Declaration> outputs = new HashMap<>();
        for (int index = 0; index < declarations.size(); index++) {
            Declaration declaration = declarations.get(index);
            Path stage = Files.createDirectories(scratch.resolve("contract-" + index));
            generate(declaration, stage);
            try (Stream<Path> files = Files.walk(stage)) {
                for (Path generated : files.filter(Files::isRegularFile).toList()) {
                    Path name = stage.relativize(generated);
                    Declaration previous = outputs.putIfAbsent(name, declaration);
                    if (previous != null) {
                        throw new GradleException("Duplicate Saul adapter " + name + " from "
                                + previous.description() + " and " + declaration.description());
                    }
                    Path destination = combined.resolve(name);
                    Files.createDirectories(destination.getParent());
                    Files.copy(generated, destination);
                }
            }
        }
        getFileOperations().sync(spec -> {
            spec.from(combined);
            spec.into(getOutputDirectory());
        });
    }

    @Nested
    public List<Declaration> getResolvedContracts() {
        List<Declaration> explicit = getContracts().get();
        List<Declaration> declarations = new ArrayList<>(explicit);
        getResourceRoot().getAsFileTree().matching(patterns -> patterns.include("**/*" + LAWS_SUFFIX))
                .getFiles().stream()
                .filter(file -> explicit.stream().noneMatch(entry -> entry.laws.equals(file)))
                .sorted()
                .forEach(laws -> {
                    String name = laws.getName().substring(0, laws.getName().length() - LAWS_SUFFIX.length());
                    File proof = new File(laws.getParentFile(), name + PROOF_SUFFIX);
                    declarations.add(new Declaration(name, laws, proof.isFile() ? proof : null, name, null));
                });
        Path root = getResourceRoot().get().getAsFile().toPath();
        return declarations.stream().map(declaration -> declaration.withResources(root)).toList();
    }

    private void generate(Declaration declaration, Path stage) {
        List<String> args = new ArrayList<>(List.of("--laws", declaration.laws.getAbsolutePath(),
                "--machine", declaration.machine, "--package",
                declaration.packageName == null ? getPackageName().get() : declaration.packageName,
                "--output", stage.toString(), "--numeric-mode", getNumericMode().get()));
        if (declaration.proof != null) args.addAll(List.of("--proof", declaration.proof.getAbsolutePath()));
        if (!declaration.resources.isEmpty()) {
            args.addAll(List.of("--resource-root", getResourceRoot().get().getAsFile().getAbsolutePath()));
        }
        getExecOperations().javaexec(spec -> {
            spec.classpath(getGeneratorClasspath());
            spec.getMainClass().set("dev.saul4j.codegen.ContractGenerator");
            if (JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_22)) {
                spec.jvmArgs("--enable-native-access=ALL-UNNAMED");
            }
            spec.args(args);
        });
    }

    public static final class Declaration {
        private final String name;
        private final File laws;
        private final File proof;
        private final String machine;
        private final String packageName;
        private final List<String> resources;

        Declaration(SaulExtension.Contract contract) {
            this(contract.getName(), contract.getLaws().isPresent() ? contract.getLaws().get().getAsFile() : null,
                    contract.getProof().isPresent() ? contract.getProof().get().getAsFile() : null,
                    contract.getMachine().get(), contract.getPackageName().getOrNull());
            if (laws == null) throw new GradleException("Saul contract '" + name + "' needs a laws file");
            if (proof != null && !proof.isFile()) {
                throw new GradleException("Saul contract '" + name + "' proof file does not exist: " + proof);
            }
        }

        private Declaration(String name, File laws, File proof, String machine, String packageName) {
            this(name, laws, proof, machine, packageName, List.of());
        }

        private Declaration(String name, File laws, File proof, String machine, String packageName,
                            List<String> resources) {
            this.name = name;
            this.laws = laws;
            this.proof = proof;
            this.machine = machine;
            this.packageName = packageName;
            this.resources = resources;
        }

        private Declaration withResources(Path root) {
            if (!Files.isDirectory(root) || !laws.isFile()) return this;
            try {
                Path directory = root.toRealPath();
                Path lawsPath = laws.toPath().toRealPath();
                Path proofPath = proof == null ? null : proof.toPath().toRealPath();
                if (!lawsPath.startsWith(directory) || (proofPath != null && !proofPath.startsWith(directory))) {
                    return this;
                }
                List<String> names = new ArrayList<>();
                names.add(resource(directory, lawsPath));
                if (proofPath != null) names.add(resource(directory, proofPath));
                return new Declaration(name, laws, proof, machine, packageName, List.copyOf(names));
            } catch (IOException failure) {
                throw new GradleException("Cannot resolve Saul resources for " + description(), failure);
            }
        }

        private static String resource(Path root, Path file) {
            return root.relativize(file).toString().replace(File.separatorChar, '/');
        }

        @Input public String getName() { return name; }
        @InputFile @PathSensitive(PathSensitivity.RELATIVE) public File getLaws() { return laws; }
        @Optional @InputFile @PathSensitive(PathSensitivity.RELATIVE) public File getProof() { return proof; }
        @Input public String getMachine() { return machine; }
        @Optional @Input public String getPackageName() { return packageName; }
        @Input public List<String> getResources() { return resources; }

        private String description() { return laws + " (" + machine + ", declaration " + name + ")"; }
    }
}
