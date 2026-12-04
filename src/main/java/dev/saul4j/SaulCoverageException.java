package dev.saul4j;

/** The service conformed, but at least one required coverage target was not met. */
public final class SaulCoverageException extends AssertionError {
    private static final long serialVersionUID = 1L;
    private final SaulCoverageReport report;

    public SaulCoverageException(SaulCoverageReport report) {
        super("Required Saul coverage was not met for " + report.getMachine() + ": " + report.getRequirements());
        this.report = report;
    }

    public SaulCoverageReport getReport() { return report; }
}
