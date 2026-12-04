package dev.saul4j.codegen;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Generates a Java 11 adapter from the native description of a verified machine. */
public final class ContractGenerator {
    private ContractGenerator() {}

    /** Controls the Java representation of Saul's integer types. */
    public enum NumericMode {
        /** Use BigInteger for every integer. This is the default. */
        BIG_INTEGER,
        /** Use the smallest signed Java primitive that covers each declared range. */
        COMPACT;

        private static NumericMode parse(String value) {
            switch (value) {
                case "big-integer": return BIG_INTEGER;
                case "compact": return COMPACT;
                default: throw new IllegalArgumentException("Invalid --numeric-mode: " + value
                        + ". Expected big-integer or compact.");
            }
        }
    }

    /**
     * Entry point for build tools. Pass --laws, optional --proof, --machine, --package and --output.
     * The output argument is a Java source root. Optional --numeric-mode
     * accepts big-integer (default) or compact. Optional --resource-root sets
     * the directory relative to which classpath resource names are computed.
     */
    public static void main(String[] args) throws IOException {
        if (args.length % 2 != 0) throw usage();
        Map<String, String> options = new LinkedHashMap<>();
        Set<String> names = Set.of("--laws", "--proof", "--machine", "--package", "--output",
                "--resource-root", "--numeric-mode");
        for (int i = 0; i < args.length; i += 2) {
            if (!names.contains(args[i]) || options.putIfAbsent(args[i], args[i + 1]) != null) throw usage();
        }
        String proof = options.get("--proof");
        generate(Path.of(required(options, "--laws")), proof == null ? null : Path.of(proof),
                required(options, "--machine"), required(options, "--package"),
                NumericMode.parse(options.getOrDefault("--numeric-mode", "big-integer")),
                Path.of(required(options, "--output")),
                options.containsKey("--resource-root") ? Path.of(options.get("--resource-root")) : null);
    }

    /** Writes the generated Java source and returns its path. */
    public static Path generate(Path laws, Path proof, String machine, String packageName, Path output)
            throws IOException {
        return generate(laws, proof, machine, packageName, NumericMode.BIG_INTEGER, output, null);
    }

    /** Writes the adapter using the supplied classpath resource root. */
    public static Path generate(Path laws, Path proof, String machine, String packageName, Path output, Path resourceRoot)
            throws IOException {
        return generate(laws, proof, machine, packageName, NumericMode.BIG_INTEGER, output, resourceRoot);
    }

    /** Writes the adapter using the selected integer representation and returns its path. */
    public static Path generate(Path laws, Path proof, String machine, String packageName,
                                NumericMode numericMode, Path output) throws IOException {
        return generate(laws, proof, machine, packageName, numericMode, output, null);
    }

    /** Writes the adapter using the selected integer representation and classpath resource root. */
    public static Path generate(Path laws, Path proof, String machine, String packageName,
                                NumericMode numericMode, Path output, Path resourceRoot) throws IOException {
        Objects.requireNonNull(numericMode, "numericMode");
        String lawsResource = resourceRoot == null ? null : resource(resourceRoot, laws);
        String proofResource = resourceRoot == null || proof == null ? null : resource(resourceRoot, proof);
        MachineSchema schema;
        try {
            packageName = MachineSchema.packageName(packageName);
            NativeBackend backend = NativeLoader.load();
            long bundle = backend.bundleCompile(bytes(laws.toString()), Files.readAllBytes(laws),
                    proof == null ? null : bytes(proof.toString()), proof == null ? null : Files.readAllBytes(proof));
            if (bundle == 0) throw new IllegalArgumentException("libsaul could not allocate a contract bundle");
            try {
                Object result = JsonCodec.parse(backend.bundleVerify(bundle));
                if (!(result instanceof Map<?, ?>) || !Boolean.TRUE.equals(((Map<?, ?>) result).get("ok"))) {
                    throw new IllegalArgumentException("contract verification failed " + JsonCodec.writeString(result));
                }
                schema = MachineSchema.read(JsonCodec.parse(backend.machineDescribe(bundle, bytes(machine))), numericMode);
            } finally {
                backend.bundleFree(bundle);
            }
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException(laws + " (" + machine + "): " + failure.getMessage(), failure);
        }
        Path target = output.resolve(packageName.replace('.', '/')).resolve(schema.interfaceName + ".java");
        Files.createDirectories(target.getParent());
        Files.writeString(target, JavaSource.render(schema, packageName, lawsResource, proofResource), StandardCharsets.UTF_8);
        return target;
    }

    private static String resource(Path root, Path file) throws IOException {
        Path directory = root.toRealPath();
        Path source = file.toRealPath();
        if (!source.startsWith(directory)) throw new IllegalArgumentException(source + " outside resource root " + directory);
        return directory.relativize(source).toString().replace(java.io.File.separatorChar, '/');
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String required(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.isEmpty()) throw usage();
        return value;
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Usage: ContractGenerator --laws FILE [--proof FILE] --machine NAME"
                + " --package PACKAGE --output DIRECTORY [--resource-root DIRECTORY] [--numeric-mode big-integer|compact]");
    }
}
