package dev.saul4j;

import java.nio.file.Path;
import java.util.Objects;

/** Selects a witness file and the bounds for deterministic coverage search. */
public final class SaulWitnessOptions {
    private final Path path;
    private final boolean replayOnly;
    private final int depth;
    private final int states;
    private final int inputs;

    public SaulWitnessOptions(Path path, int depth, int states, int inputs) {
        this(path, depth, states, inputs, false);
    }

    /** Selects saved inputs without generating traces or refreshing the file. */
    public static SaulWitnessOptions replayOnly(Path path) {
        return new SaulWitnessOptions(path, 0, 0, 0, true);
    }

    public boolean isReplayOnly() { return replayOnly; }

    private SaulWitnessOptions(Path path, int depth, int states, int inputs, boolean replayOnly) {
        this.replayOnly = replayOnly;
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
