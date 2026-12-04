package dev.saul4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/** Immutable evidence from a Java conformance failure. */
public final class SaulViolation {
    /** Native replay verdict kinds. The raw code remains available for UNKNOWN. */
    public enum Kind {
        MATCHED, STATUS_MISMATCH, FIELD_MISMATCH, REASON_MISMATCH, HOST_CRASH,
        EFFECT_MISSING, EFFECT_EXTRA, EFFECT_ARGUMENTS, EFFECT_FORBIDDEN, EFFECT_ORDER, UNKNOWN;

        private static Kind fromWire(String code) {
            switch (code) {
                case "matched": return MATCHED;
                case "status_mismatch": return STATUS_MISMATCH;
                case "field_mismatch": return FIELD_MISMATCH;
                case "reason_mismatch": return REASON_MISMATCH;
                case "host_crash": return HOST_CRASH;
                case "effect_missing": return EFFECT_MISSING;
                case "effect_extra": return EFFECT_EXTRA;
                case "effect_arguments": return EFFECT_ARGUMENTS;
                case "effect_forbidden": return EFFECT_FORBIDDEN;
                case "effect_order": return EFFECT_ORDER;
                default: return UNKNOWN;
            }
        }
    }

    public enum StatusDirection { MISSING_REJECTION, UNEXPECTED_REJECTION }

    /** Shape of the expected or observed evidence in a replay verdict. */
    public enum Category { NULL, INTEGER, BOOLEAN, SYMBOL, VARIANT, RECORD, LIST, TEXT, STATUS, REJECTION_REASON }

    /** Matches the declared action of a violation from a specific machine. */
    public static Predicate<Identity> actionSelector(String machine, String action) {
        return failure -> machine.equals(failure.getMachine()) && action.equals(failure.getAction());
    }

    /** Matches a monitored effect discrepancy for the named operation. */
    public static Predicate<Identity> effectSelector(String machine, String effect) {
        FieldPath path = FieldPath.field(machine, "effects").child(effect);
        return failure -> {
            switch (failure.getVerdictKind()) {
                case EFFECT_MISSING:
                case EFFECT_EXTRA:
                case EFFECT_ARGUMENTS:
                case EFFECT_FORBIDDEN:
                case EFFECT_ORDER:
                    return path.matchesPath(failure);
                default:
                    return false;
            }
        };
    }

    /** Immutable field selector. Generated subclasses supply schema-checked path segments. */
    public static class FieldPath implements Predicate<Identity> {
        private final String machine;
        private final Segment tail;

        private FieldPath(String machine, Segment tail) {
            this.machine = machine;
            this.tail = tail;
        }

        protected FieldPath(FieldPath path) {
            this(path.machine, path.tail);
        }

        public static FieldPath field(String machine, String field) {
            return new FieldPath(machine, new Segment(null, field));
        }

        protected final FieldPath child(String field) {
            return new FieldPath(machine, new Segment(tail, field));
        }

        protected final FieldPath argument(int index) {
            return new FieldPath(machine, new Segment(new Segment(tail, "$args"), (long) index));
        }

        @Override public final boolean test(Identity failure) {
            return failure.isKind(Kind.FIELD_MISMATCH) && matchesPath(failure);
        }

        private boolean matchesPath(Identity failure) {
            List<?> wirePath = failure.getFieldPath();
            if (!machine.equals(failure.getMachine()) || tail.size != wirePath.size()) return false;
            for (Segment segment = tail; segment != null; segment = segment.parent) {
                if (!segment.value.equals(wirePath.get(segment.size - 1))) return false;
            }
            return true;
        }

        private static final class Segment {
            final Segment parent;
            final Object value;
            final int size;

            Segment(Segment parent, Object value) {
                this.parent = parent;
                this.value = value;
                this.size = parent == null ? 1 : parent.size + 1;
            }
        }
    }

    /** Matches a constructor at this exact field path on one side of a verdict. */
    public static class VariantPath extends FieldPath {
        private final String constructor;

        protected VariantPath(FieldPath path, String constructor) {
            super(path);
            this.constructor = constructor;
        }

        public final boolean expects(Identity failure) {
            return test(failure) && failure.expectsVariant(constructor);
        }

        public final boolean observes(Identity failure) {
            return test(failure) && failure.observesVariant(constructor);
        }
    }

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
    public Kind getVerdictKind() { return identity.getVerdictKind(); }
    public Optional<StatusDirection> getStatusDirection() { return identity.getStatusDirection(); }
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
        private final Kind verdictKind;
        private final StatusDirection statusDirection;
        private final List<?> fieldPath;
        private final String lawName;
        private final String expectedCategory;
        private final String actualCategory;
        private final String crashType;
        private final Map<String, Object> choices;

        private Identity(String machine, String action, String kind, List<?> fieldPath, String lawName,
                         Object expected, Object actual, Throwable cause, Map<String, Object> choices) {
            this.machine = machine;
            this.action = action;
            this.kind = kind;
            this.verdictKind = Kind.fromWire(kind);
            this.statusDirection = statusDirection(verdictKind, expected, actual);
            this.fieldPath = List.copyOf(fieldPath);
            this.lawName = lawName;
            this.expectedCategory = category(verdictKind, expected);
            this.actualCategory = category(verdictKind, actual);
            this.crashType = verdictKind == Kind.HOST_CRASH && cause != null ? cause.getClass().getName() : null;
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
                    (String) verdict.get("law"), verdict.get("expected"), verdict.get("actual"), cause, choices);
        }

        public String getMachine() { return machine; }
        public String getAction() { return action; }
        public String getKind() { return kind; }
        public Kind getVerdictKind() { return verdictKind; }
        public Optional<StatusDirection> getStatusDirection() { return Optional.ofNullable(statusDirection); }
        public boolean isKind(Kind kind) { return verdictKind == kind; }
        public List<?> getFieldPath() { return fieldPath; }
        public Optional<String> getLawName() { return Optional.ofNullable(lawName); }
        public String getExpectedCategory() { return expectedCategory; }
        public String getActualCategory() { return actualCategory; }
        public Category getExpectedCategoryType() { return categoryType(expectedCategory); }
        public Category getActualCategoryType() { return categoryType(actualCategory); }
        public boolean expectsVariant(String constructor) { return expectedCategory.equals("variant:" + constructor); }
        public boolean observesVariant(String constructor) { return actualCategory.equals("variant:" + constructor); }
        public boolean expectsRejectionReason(String reason) {
            return verdictKind == Kind.REASON_MISMATCH && expectedCategory.equals("value:" + reason);
        }
        public boolean observesRejectionReason(String reason) {
            return verdictKind == Kind.REASON_MISMATCH && actualCategory.equals("value:" + reason);
        }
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

        private static StatusDirection statusDirection(Kind kind, Object expected, Object actual) {
            if (kind != Kind.STATUS_MISMATCH) return null;
            if ("rejected".equals(expected) && "accepted".equals(actual)) return StatusDirection.MISSING_REJECTION;
            if ("accepted".equals(expected) && "rejected".equals(actual)) return StatusDirection.UNEXPECTED_REJECTION;
            return null;
        }

        private Category categoryType(String category) {
            int separator = category.indexOf(':');
            String type = separator < 0 ? category : category.substring(0, separator);
            switch (type) {
                case "null": return Category.NULL;
                case "integer": return Category.INTEGER;
                case "boolean": return Category.BOOLEAN;
                case "symbol": return Category.SYMBOL;
                case "variant": return Category.VARIANT;
                case "record": return Category.RECORD;
                case "list": return Category.LIST;
                case "text": return Category.TEXT;
                case "value": return verdictKind == Kind.REASON_MISMATCH ? Category.REJECTION_REASON : Category.STATUS;
                default: throw new IllegalStateException("Unknown evidence category: " + type);
            }
        }

        private static String category(Kind kind, Object evidence) {
            if (kind == Kind.STATUS_MISMATCH || kind == Kind.REASON_MISMATCH || kind == Kind.HOST_CRASH) {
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
