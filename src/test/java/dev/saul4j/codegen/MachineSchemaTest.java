package dev.saul4j.codegen;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

final class MachineSchemaTest {
    @Test
    void accountDescriptionFromMinorTwoGeneratesTheSameAdapter() throws Exception {
        Path laws = Path.of(getClass().getResource("/contracts/Account.laws.saul").toURI());
        Path proof = Path.of(getClass().getResource("/contracts/Account.proof.saul").toURI());
        NativeBackend nativeBackend = NativeLoader.load();
        long bundle = nativeBackend.bundleCompile(bytes(laws.toString()), Files.readAllBytes(laws),
                bytes(proof.toString()), Files.readAllBytes(proof));
        try {
            String description = new String(nativeBackend.machineDescribe(bundle, bytes("Account")),
                    StandardCharsets.UTF_8);
            assertFalse(description.contains("\"world_type\""));
            String older = description.replace("\"minor\":3", "\"minor\":2");
            assertNotEquals(description, older);
            String originalJava = JavaSource.render(MachineSchema.read(JsonCodec.parse(bytes(description))), "test");
            String olderJava = JavaSource.render(MachineSchema.read(JsonCodec.parse(bytes(older))), "test");
            assertEquals(originalJava, olderJava);
        } finally {
            nativeBackend.bundleFree(bundle);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
