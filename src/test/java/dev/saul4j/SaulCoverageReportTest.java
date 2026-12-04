package dev.saul4j;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class SaulCoverageReportTest {
    @Test void looksUpOptionalAndRequiredTargetsByName() {
        Map<String, Object> span = Map.of("source", "Router.saul", "start", 5L, "end", 12L);
        Map<String, Object> hit = Map.of("name", "a", "count", 2L, "eligibility", "eligible", "span", span);
        Map<String, Object> unhit = Map.of("name", "b", "count", 0L, "eligibility", "eligible");
        Map<String, Object> unsupported = Map.of("name", "c", "count", 0L,
                "eligibility", "unsupported", "reason", "unsupported premise");
        for (List<Map<String, Object>> order : List.of(List.of(hit, unhit, unsupported), List.of(unsupported, hit, unhit))) {
            SaulCoverageReport report = new SaulCoverageReport(Map.of("targets", order,
                    "requirements", List.of(), "requirements_met", true));
            assertTrue(report.requirementsMet());
            assertEquals(SaulCoverageReport.Status.HIT, report.statusOf("a").getStatus());
            assertEquals(2L, report.statusOf("a").getHitCount());
            assertEquals(span, report.statusOf("a").getSourceSpan().orElseThrow());
            assertEquals(SaulCoverageReport.Status.UNHIT, report.statusOf("b").getStatus());
            assertTrue(report.statusOf("b").isEligible());
            assertEquals(SaulCoverageReport.Status.UNSUPPORTED, report.statusOf("c").getStatus());
            assertEquals("unsupported premise", report.statusOf("c").getUnsupportedReason().orElseThrow());
            assertEquals(SaulCoverageReport.Status.UNKNOWN, report.statusOf("missing").getStatus());
            assertFalse(report.statusOf("missing").isEligible());
        }
    }
}
