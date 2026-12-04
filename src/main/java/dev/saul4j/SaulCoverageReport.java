package dev.saul4j;

import java.util.List;
import java.util.Map;

/** Coverage attributed by libsaul to observed actions in a verification run. */
public final class SaulCoverageReport {
    private final Map<String, Object> report;

    public SaulCoverageReport(Map<String, Object> report) {
        this.report = SaulViolation.copyObject(report);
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
