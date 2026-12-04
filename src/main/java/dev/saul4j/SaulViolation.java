package dev.saul4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable evidence from a Java conformance failure. */
public final class SaulViolation {
    private final long seed;
    private final String machine;
    private final Map<String, Object> originalTrace;
    private final Map<String, Object> bestTrace;
    private final Evidence originalEvidence;
    private final Evidence bestEvidence;
    private final List<Throwable> cleanupFailures;
    private final Identity identity;

    public SaulViolation(long seed, String machine, String location, Map<String, Object> originalTrace,
                         Map<String, Object> bestTrace, Map<String, Object> verdict) {
        this(seed, machine, originalTrace, bestTrace, new Evidence(location, verdict, null),
                new Evidence(location, verdict, null), List.of());
    }

    public SaulViolation(long seed, String machine, Map<String, Object> originalTrace, Map<String, Object> bestTrace,
                         Evidence originalEvidence, Evidence bestEvidence, List<Throwable> cleanupFailures) {
        this.seed = seed;
        this.machine = machine;
        this.originalTrace = copyObject(originalTrace);
        this.bestTrace = copyObject(bestTrace);
        this.originalEvidence = originalEvidence;
        this.bestEvidence = bestEvidence;
        this.cleanupFailures = List.copyOf(cleanupFailures);
        this.identity = Identity.fromVerdict(machine, bestEvidence.verdict, bestEvidence.cause, bestEvidence.choices);
    }

    public long getSeed() { return seed; }
    public String getMachine() { return machine; }
    public String getLocation() { return bestEvidence.getLocation(); }
    public Map<String, Object> getOriginalTrace() { return originalTrace; }
    public Map<String, Object> getBestTrace() { return bestTrace; }
    public Evidence getOriginalEvidence() { return originalEvidence; }
    public Evidence getBestEvidence() { return bestEvidence; }
    public List<Throwable> getCleanupFailures() { return cleanupFailures; }
    public String getKind() { return identity.getKind(); }
    public String getAction() { return identity.getAction(); }
    public List<?> getFieldPath() { return identity.getFieldPath(); }
    public Object getExpected() { return bestEvidence.getExpected(); }
    public Object getActual() { return bestEvidence.getActual(); }
    public Optional<String> getLawName() { return identity.getLawName(); }
    public Identity getIdentity() { return identity; }

    static Map<String, Object> copyObject(Map<String, Object> value) {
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

    /** The verdict and any host failure observed during a specific replay. */
    public static final class Evidence {
        private final String location;
        private final Map<String, Object> verdict;
        private final Throwable cause;
        private final Map<String, Object> choices;

        public Evidence(String location, Map<String, Object> verdict, Throwable cause) {
            this(location, verdict, cause, Map.of());
        }

        public Evidence(String location, Map<String, Object> verdict, Throwable cause, Map<String, Object> choices) {
            this.location = location;
            this.verdict = copyObject(verdict);
            this.cause = cause;
            this.choices = copyObject(choices);
        }

        public String getLocation() { return location; }
        public Map<String, Object> getVerdict() { return verdict; }
        public Object getExpected() { return verdict.get("expected"); }
        public Object getActual() { return verdict.get("actual"); }
        public Optional<Throwable> getCause() { return Optional.ofNullable(cause); }
        public Map<String, Object> getChoices() { return choices; }
    }

    /** Identifies a divergence across replays that use different inputs or step indices. */
    public static final class Identity {
        private final String machine;
        private final String action;
        private final String kind;
        private final List<?> fieldPath;
        private final String lawName;
        private final String expectedCategory;
        private final String actualCategory;
        private final String crashType;
        private final Map<String, Object> choices;

        private Identity(String machine, String action, String kind, List<?> fieldPath, String lawName,
                         String expectedCategory, String actualCategory, String crashType, Map<String, Object> choices) {
            this.machine = machine;
            this.action = action;
            this.kind = kind;
            this.fieldPath = List.copyOf(fieldPath);
            this.lawName = lawName;
            this.expectedCategory = expectedCategory;
            this.actualCategory = actualCategory;
            this.crashType = crashType;
            this.choices = copyObject(choices);
        }

        /** Derives the identity from a structured native verdict and any host failure. */
        public static Identity fromVerdict(String machine, Map<String, Object> verdict, Throwable cause) {
            return fromVerdict(machine, verdict, cause, Map.of());
        }

        public static Identity fromVerdict(String machine, Map<String, Object> verdict, Throwable cause,
                                           Map<String, Object> choices) {
            String kind = (String) verdict.get("kind");
            return new Identity(machine, (String) verdict.get("action"), kind, (List<?>) verdict.get("field_path"),
                    (String) verdict.get("law"), category(kind, verdict.get("expected")),
                    category(kind, verdict.get("actual")), "host_crash".equals(kind) && cause != null
                            ? cause.getClass().getName() : null, choices);
        }

        public String getMachine() { return machine; }
        public String getAction() { return action; }
        public String getKind() { return kind; }
        public List<?> getFieldPath() { return fieldPath; }
        public Optional<String> getLawName() { return Optional.ofNullable(lawName); }
        public String getExpectedCategory() { return expectedCategory; }
        public String getActualCategory() { return actualCategory; }
        public Optional<String> getCrashType() { return Optional.ofNullable(crashType); }
        public Map<String, Object> getChoices() { return choices; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Identity)) return false;
            Identity identity = (Identity) other;
            return machine.equals(identity.machine) && action.equals(identity.action) && kind.equals(identity.kind)
                    && fieldPath.equals(identity.fieldPath) && Objects.equals(lawName, identity.lawName)
                    && expectedCategory.equals(identity.expectedCategory) && actualCategory.equals(identity.actualCategory)
                    && Objects.equals(crashType, identity.crashType) && choices.equals(identity.choices);
        }

        @Override public int hashCode() {
            return Objects.hash(machine, action, kind, fieldPath, lawName, expectedCategory, actualCategory, crashType, choices);
        }

        @Override public String toString() {
            return machine + "." + action + " " + kind + " " + fieldPath + " (expected " + expectedCategory
                    + ", actual " + actualCategory + ")"
                    + (lawName == null ? "" : " for " + lawName)
                    + (crashType == null ? "" : " from " + crashType);
        }

        private static String category(String kind, Object evidence) {
            if ("status_mismatch".equals(kind) || "reason_mismatch".equals(kind) || "host_crash".equals(kind)) {
                return evidence == null ? "null" : "value:" + evidence;
            }
            if (evidence == null) return "null";
            if (evidence instanceof Number) return "integer";
            if (evidence instanceof Boolean) return "boolean:" + evidence;
            if (evidence instanceof Map<?, ?>) {
                Map<?, ?> object = (Map<?, ?>) evidence;
                if (object.containsKey("$sym")) return "symbol:" + object.get("$sym");
                if (object.containsKey("$variant")) return "variant:" + object.get("$variant");
                return "record";
            }
            if (evidence instanceof List<?>) return "list";
            return "text:" + evidence;
        }
    }
}
