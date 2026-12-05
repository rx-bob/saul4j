package dev.saul4j.internal.verify;

import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;

import java.util.Map;

/** Loads a versioned expression export from a verified native bundle. */
public final class ObligationExport {
    public static final int VERSION = 1;

    private ObligationExport() {}

    public static Map<String, Object> load(NativeBackend backend, long bundle, byte[] machine) {
        final byte[] response;
        try {
            response = backend.machineExportObligations(bundle, machine, VERSION);
        } catch (UnsatisfiedLinkError failure) {
            throw new IllegalArgumentException("libsaul does not provide obligation export version " + VERSION, failure);
        }
        return parse(response);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parse(byte[] response) {
        Object root = JsonCodec.parse(response);
        if (!(root instanceof Map)) throw new IllegalArgumentException("Invalid libsaul obligation export");
        Map<String, Object> document = (Map<String, Object>) root;
        if (Boolean.FALSE.equals(document.get("ok"))) {
            String message = String.valueOf(document.get("error"));
            if (document.containsKey("node")) message += " " + document.get("node");
            if (document.containsKey("file")) {
                message += " at " + document.get("file") + ":" + document.get("line") + ":" + document.get("column");
            }
            throw new IllegalArgumentException(message);
        }
        if (!Boolean.TRUE.equals(document.get("ok"))) {
            throw new IllegalArgumentException("Invalid libsaul obligation export");
        }
        if (!Long.valueOf(VERSION).equals(document.get("version"))) {
            throw new IllegalArgumentException("Unsupported libsaul obligation export version " + document.get("version"));
        }
        return document;
    }
}
