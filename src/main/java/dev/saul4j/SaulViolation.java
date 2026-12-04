package dev.saul4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Immutable evidence from a Java conformance failure. */
public final class SaulViolation {
    private final long seed;
    private final String machine;
    private final String location;
    private final Map<String, Object> originalTrace;
    private final Map<String, Object> bestTrace;
    private final Map<String, Object> verdict;

    public SaulViolation(long seed, String machine, String location, Map<String, Object> originalTrace,
                         Map<String, Object> bestTrace, Map<String, Object> verdict) {
        this.seed = seed;
        this.machine = machine;
        this.location = location;
        this.originalTrace = copyObject(originalTrace);
        this.bestTrace = copyObject(bestTrace);
        this.verdict = copyObject(verdict);
    }

    public long getSeed() { return seed; }
    public String getMachine() { return machine; }
    public String getLocation() { return location; }
    public Map<String, Object> getOriginalTrace() { return originalTrace; }
    public Map<String, Object> getBestTrace() { return bestTrace; }
    public String getKind() { return (String) verdict.get("kind"); }
    public String getAction() { return (String) verdict.get("action"); }
    public List<?> getFieldPath() { return (List<?>) verdict.get("field_path"); }
    public Object getExpected() { return verdict.get("expected"); }
    public Object getActual() { return verdict.get("actual"); }
    public Optional<String> getLawName() { return Optional.ofNullable((String) verdict.get("law")); }

    private static Map<String, Object> copyObject(Map<String, Object> value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        value.forEach((name, entry) -> copy.put(name, copyValue(entry)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> object = (Map<String, Object>) value;
            return copyObject(object);
        }
        if (value instanceof List<?>) {
            List<Object> copy = new ArrayList<>();
            for (Object entry : (List<?>) value) copy.add(copyValue(entry));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }
}
