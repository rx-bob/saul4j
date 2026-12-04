package dev.saul4j.internal;

public final class NativeLoader {
    private NativeLoader() {}

    public static NativeBackend load() {
        String backend = System.getProperty("saul4j.backend", "jni");
        if (backend.equals("jni")) return new JniBackend();
        throw new IllegalArgumentException("Unsupported saul4j backend on this JVM: " + backend);
    }
}
