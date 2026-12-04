package dev.saul4j;

import java.nio.file.Path;
import java.util.Objects;

/** Selects a witness file and the bounds for deterministic coverage search. */
public final class SaulWitnessOptions {
    private final Path path;
    private final int depth;
    private final int states;
    private final int inputs;

    public SaulWitnessOptions(Path path, int depth, int states, int inputs) {
        if (depth < 0 || states < 0 || inputs < 0) {
            throw new IllegalArgumentException("Witness search limits must be nonnegative");
        }
        this.path = Objects.requireNonNull(path, "path");
        this.depth = depth;
        this.states = states;
        this.inputs = inputs;
    }

    public Path getPath() { return path; }
    public int getDepth() { return depth; }
    public int getStates() { return states; }
    public int getInputs() { return inputs; }
}
