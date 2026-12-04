package dev.saul4j.internal;

public final class NativeLoader {
    private NativeLoader() {}

    public static NativeBackend load() {
        String backend = System.getProperty("saul4j.backend", "panama");
        switch (backend) {
            case "jni": return new JniBackend();
            case "panama": return new PanamaBackend();
            default: throw new IllegalArgumentException("Unsupported saul4j backend: " + backend);
        }
    }
}
