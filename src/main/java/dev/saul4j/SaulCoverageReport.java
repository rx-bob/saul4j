package dev.saul4j;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;

/** Coverage attributed by libsaul to observed actions in a verification run. */
public final class SaulCoverageReport {
    private final Map<String, Object> report;

    public enum Status { HIT, UNHIT, UNSUPPORTED, UNKNOWN }

    public static final class Target {
        private final String name;
        private final Status status;
        private final long count;
        private final String reason;
        private final Map<String, Object> span;

        private Target(String name, Status status, long count, String reason, Map<String, Object> span) {
            this.name = name;
            this.status = status;
            this.count = count;
            this.reason = reason;
            this.span = span;
        }

        public String getName() { return name; }
        public Status getStatus() { return status; }
        public boolean isEligible() { return status == Status.HIT || status == Status.UNHIT; }
        public long getHitCount() { return count; }
        public Optional<String> getUnsupportedReason() { return Optional.ofNullable(reason); }
        public Optional<Map<String, Object>> getSourceSpan() { return Optional.ofNullable(span); }
    }

    private final Map<String, Target> targets = new HashMap<>();

    public SaulCoverageReport(Map<String, Object> report) {
        this.report = SaulViolation.copyObject(report);
        for (Map<String, Object> entry : entries("targets")) {
            String name = (String) entry.get("name");
            long count = ((Number) entry.get("count")).longValue();
            Status status = "unsupported".equals(entry.get("eligibility")) ? Status.UNSUPPORTED
                    : count > 0 ? Status.HIT : Status.UNHIT;
            targets.put(name, new Target(name, status, count, (String) entry.get("reason"), object(entry.get("span"))));
        }
    }

    public Target statusOf(String name) {
        Target known = targets.get(name);
        return known != null ? known : new Target(name, Status.UNKNOWN, 0, null, null);
    }

    public String getMachine() { return (String) report.get("machine"); }
    public String getContractId() { return (String) report.get("contract_id"); }
    /** The native search result, including the limits and number of explored states. */
    public Map<String, Object> getWitnessSearch() {
        Object search = report.get("witness_search");
        return search == null ? Map.of() : object(search);
    }
    /** Diagnostics about saved witnesses that could not be used. */
    @SuppressWarnings("unchecked")
    public List<String> getWitnessDiagnostics() {
        Object diagnostics = report.get("witness_diagnostics");
        return diagnostics == null ? List.of() : (List<String>) diagnostics;
    }
    public long getSnapshots() { return ((Number) report.get("snapshots")).longValue(); }
    public boolean requirementsMet() { return Boolean.TRUE.equals(report.get("requirements_met")); }
    public List<Map<String, Object>> getActions() { return entries("actions"); }
    public List<Map<String, Object>> getBranches() { return entries("branches"); }
    public List<Map<String, Object>> getFields() { return entries("fields"); }
    public List<Map<String, Object>> getTargets() { return entries("targets"); }
    public List<Map<String, Object>> getRequirements() { return entries("requirements"); }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> entries(String name) {
        return (List<Map<String, Object>>) report.get(name);
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }
}
