package dev.saul4j.codegen;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

final class MachineSchemaTest {
    @Test
    void accountDescriptionFromMinorTwoGeneratesTheSameAdapter() throws Exception {
        Path laws = Path.of(getClass().getResource("/contracts/Account.laws.saul").toURI());
        Path proof = Path.of(getClass().getResource("/contracts/Account.proof.saul").toURI());
        NativeBackend nativeBackend = NativeLoader.load();
        long bundle = nativeBackend.bundleCompile(bytes(laws.toString()), Files.readAllBytes(laws),
                bytes(proof.toString()), Files.readAllBytes(proof));
        try {
            Map<?, ?> description = (Map<?, ?>) JsonCodec.parse(nativeBackend.machineDescribe(bundle, bytes("Account")));
            assertFalse(description.containsKey("world_type"));
            assertEquals(List.of(), description.get("effects"));
            Map<Object, Object> older = new LinkedHashMap<>(description);
            older.put("schema_version", Map.of("major", 1L, "minor", 2L));
            older.remove("effects");
            String originalJava = JavaSource.render(MachineSchema.read(description), "test");
            String olderJava = JavaSource.render(MachineSchema.read(older), "test");
            assertEquals(originalJava, olderJava);
        } finally {
            nativeBackend.bundleFree(bundle);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
