package dev.saul4j.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

final class NativeLibraries {
    private static boolean jniLoaded;

    private NativeLibraries() {}

    static synchronized void loadJni() {
        if (!jniLoaded) {
            System.load(resolve("saul4j_jni").toString());
            jniLoaded = true;
        }
    }

    static Path resolve(String name) {
        String filename = System.mapLibraryName(name);
        String directory = System.getProperty("saul4j.nativeDir");
        if (directory != null) return Path.of(directory, filename).toAbsolutePath();

        try (InputStream source = NativeLibraries.class.getResourceAsStream("/native/" + filename)) {
            if (source == null) throw new UnsatisfiedLinkError("Missing native library " + filename);
            Path folder = Files.createTempDirectory("saul4j-");
            folder.toFile().deleteOnExit();
            Path library = folder.resolve(filename);
            Files.copy(source, library);
            library.toFile().deleteOnExit();
            return library;
        } catch (IOException failure) {
            UnsatisfiedLinkError error = new UnsatisfiedLinkError("Cannot extract " + filename);
            error.initCause(failure);
            throw error;
        }
    }
}
