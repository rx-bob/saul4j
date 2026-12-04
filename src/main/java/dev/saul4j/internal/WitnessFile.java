package dev.saul4j.internal;

import dev.saul4j.SaulVerificationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class WitnessFile {
    private static final long VERSION = 1L;

    private WitnessFile() {}

    static List<Map<String, Object>> read(Path path, String machine, String contractId, List<String> diagnostics, boolean strict) {
        try {
            Map<String, Object> file = object(JsonCodec.parse(Files.readAllBytes(path)));
            if (!Long.valueOf(VERSION).equals(file.get("version"))) {
                diagnostics.add("Unsupported witness file version in " + path);
                return List.of();
            }
            if (!machine.equals(file.get("machine")) || !contractId.equals(file.get("contract_id"))) {
                diagnostics.add("Stale witness file for a different machine or contract at " + path);
                return List.of();
            }
            List<Map<String, Object>> witnesses = new ArrayList<>();
            for (Object value : array(file.get("entries"))) {
                Map<String, Object> entry = object(value);
                if (!(entry.get("target") instanceof String)) throw new IllegalArgumentException("Witness target must be a name");
                List<?> inputs = array(entry.get("init_args"));
                List<?> steps = array(entry.get("steps"));
                for (Object step : steps) {
                    Map<String, Object> transition = object(step);
                    Map<String, Object> action = object(transition.get("action"));
                    if (!(action.get("name") instanceof String) || !(action.get("args") instanceof List<?>)
                            || transition.containsKey("environment") && !Boolean.TRUE.equals(transition.get("environment"))) {
                        throw new IllegalArgumentException("Invalid witness action inputs");
                    }
                }
                witnesses.add(Map.of("target", entry.get("target"), "init_args", inputs, "steps", steps));
            }
            return witnesses;
        } catch (NoSuchFileException missing) {
            if (strict) throw fileError("Missing Saul witness file " + path, missing);
            return List.of();
        } catch (IOException | IllegalArgumentException failure) {
            throw fileError("Cannot read Saul witness file " + path, failure);
        }
    }

    static void write(Path path, String machine, String contractId, List<Map<String, Object>> entries) {
        Path destination = path.toAbsolutePath();
        try {
            Path temporary = Files.createTempFile(destination.getParent(), ".saul-witness-", ".tmp");
            try {
                Files.write(temporary, JsonCodec.write(Map.of("version", VERSION, "machine", machine,
                        "contract_id", contractId, "entries", entries)));
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            throw fileError("Cannot atomically write Saul witness file " + path, failure);
        }
    }

    private static SaulVerificationException fileError(String message, Exception failure) {
        SaulVerificationException error = new SaulVerificationException(message);
        error.initCause(failure);
        return error;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("Expected a witness object");
        return (Map<String, Object>) value;
    }

    private static List<?> array(Object value) {
        if (!(value instanceof List<?>)) throw new IllegalArgumentException("Expected a witness array");
        return (List<?>) value;
    }
}
