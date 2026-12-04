package dev.saul4j;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;

/** Owns resources acquired during one replay, including while constructing the subject. */
public final class SaulReplayScope implements AutoCloseable {
    private final Deque<AutoCloseable> resources = new ArrayDeque<>();
    private final Set<AutoCloseable> registered = Collections.newSetFromMap(new IdentityHashMap<>());
    private final SaulWorldView world;
    private final SaulWorldEffects effects;
    private boolean closed;

    public SaulReplayScope() {
        this(field -> {
            throw new IllegalStateException("Saul replay has no world view");
        });
    }

    public SaulReplayScope(SaulWorldView world) {
        this(world, (name, arguments) -> {
            throw new IllegalStateException("Saul replay has no world effects");
        });
    }

    public SaulReplayScope(SaulWorldView world, SaulWorldEffects effects) {
        this.world = Objects.requireNonNull(world, "world");
        this.effects = Objects.requireNonNull(effects, "effects");
    }

    /** Returns the read-only world view for this replay. */
    public SaulWorldView world() {
        return this::readWorld;
    }

    /** Returns the effect gateway for callbacks from this replay's subject. */
    public SaulWorldEffects effects() {
        return this::callEffect;
    }

    private synchronized Object callEffect(String name, Object... arguments) {
        if (closed) throw new IllegalStateException("Saul replay scope is closed");
        return effects.call(Objects.requireNonNull(name, "name"), arguments);
    }

    private synchronized Object readWorld(String field) {
        if (closed) throw new IllegalStateException("Saul replay scope is closed");
        return world.read(Objects.requireNonNull(field, "field"));
    }

    /** Registers an acquired resource for cleanup and returns it for use by the subject. */
    public synchronized <T extends AutoCloseable> T register(T resource) {
        Objects.requireNonNull(resource, "resource");
        if (closed) throw new IllegalStateException("Saul replay scope is closed");
        if (registered.add(resource)) resources.push(resource);
        return resource;
    }

    /** Closes acquired resources once in reverse acquisition order. */
    @Override public void close() throws Exception {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        Throwable failure = null;
        while (!resources.isEmpty()) {
            try {
                resources.pop().close();
            } catch (Throwable cleanupFailure) {
                if (failure == null) failure = cleanupFailure;
                else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
            }
        }
        registered.clear();
        if (failure instanceof Exception) throw (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        if (failure != null) throw new IllegalStateException("Saul replay cleanup failed", failure);
    }
}
