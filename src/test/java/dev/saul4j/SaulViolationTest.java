package dev.saul4j;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static dev.saul4j.SaulViolation.Category.*;
import static dev.saul4j.SaulViolation.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

final class SaulViolationTest {
    @Test
    void decodesDocumentedNativeKindsAndRetainsUnknownCodes() {
        Map<String, SaulViolation.Kind> kinds = Map.ofEntries(
                Map.entry("matched", MATCHED),
                Map.entry("status_mismatch", STATUS_MISMATCH),
                Map.entry("field_mismatch", FIELD_MISMATCH),
                Map.entry("reason_mismatch", REASON_MISMATCH),
                Map.entry("host_crash", HOST_CRASH),
                Map.entry("effect_missing", EFFECT_MISSING),
                Map.entry("effect_extra", EFFECT_EXTRA),
                Map.entry("effect_arguments", EFFECT_ARGUMENTS),
                Map.entry("effect_forbidden", EFFECT_FORBIDDEN),
                Map.entry("effect_order", EFFECT_ORDER),
                Map.entry("future_code", UNKNOWN));
        kinds.forEach((code, kind) -> {
            Map<String, Object> verdict = verdict(code, List.of(), List.of(1L), List.of(2L));
            SaulViolation violation = new SaulViolation(42, "Router", "step 1", Map.of(), Map.of(), verdict);
            assertEquals(kind, violation.getVerdictKind());
            assertEquals(code, violation.getKind());
            assertEquals(verdict, violation.getBestEvidence().getVerdict());
            assertTrue(violation.getIdentity().isKind(kind));
        });
    }

    @Test
    void derivesRejectionDirectionFromTheVerdictStatuses() {
        SaulViolation.Identity missing = identity("status_mismatch", "rejected", "accepted");
        SaulViolation.Identity unexpected = identity("status_mismatch", "accepted", "rejected");
        assertEquals(SaulViolation.StatusDirection.MISSING_REJECTION, missing.getStatusDirection().orElseThrow());
        assertEquals(SaulViolation.StatusDirection.UNEXPECTED_REJECTION, unexpected.getStatusDirection().orElseThrow());
        assertEquals(STATUS, missing.getExpectedCategoryType());
        assertTrue(identity("host_crash", "accepted", "host_crash").getStatusDirection().isEmpty());
        assertTrue(identity("status_mismatch", "new_status", "rejected").getStatusDirection().isEmpty());
    }

    @Test
    void decodesValueShapesAndReasonCategories() {
        Map<Object, SaulViolation.Category> categories = Map.of(
                1L, INTEGER, true, BOOLEAN, Map.of("$sym", "first"), SYMBOL,
                Map.of("$variant", "some", "$args", List.of(1L)), VARIANT,
                Map.of("count", 1L), RECORD, List.of(1L), LIST, "1", TEXT);
        categories.forEach((value, category) -> {
            SaulViolation.Identity field = identity("field_mismatch", value, value);
            assertEquals(category, field.getExpectedCategoryType());
            assertEquals(category, field.getActualCategoryType());
        });
        SaulViolation.Identity rejection = SaulViolation.Identity.fromVerdict("Router",
                Map.of("kind", "reason_mismatch", "action", "route", "field_path", List.of("reason"),
                        "expected", "out_of_quota"), null);
        assertEquals(REJECTION_REASON, rejection.getExpectedCategoryType());
        assertEquals(NULL, rejection.getActualCategoryType());
        assertTrue(rejection.expectsRejectionReason("out_of_quota"));
        assertFalse(rejection.observesRejectionReason("out_of_quota"));
    }

    @Test
    void broadMatcherKeepsPathConstructorAndBranchDistinctInIdentity() {
        Map<String, Object> some = Map.of("$variant", "some", "$args", List.of(1L));
        Map<String, Object> none = Map.of("$variant", "none");
        List<String> primary = List.of("primary", "t1");
        Map<String, Object> verdict = verdict("field_mismatch", primary, none, some);
        SaulViolation.Identity original = SaulViolation.Identity.fromVerdict("Router", verdict, null,
                Map.of("route", List.of(1L)));
        List<SaulViolation.Identity> others = List.of(
                SaulViolation.Identity.fromVerdict("Router",
                        verdict("field_mismatch", List.of("reverse", "t1"), none, some), null,
                        Map.of("route", List.of(1L))),
                SaulViolation.Identity.fromVerdict("Router",
                        verdict("field_mismatch", primary, some, none), null, Map.of("route", List.of(1L))),
                SaulViolation.Identity.fromVerdict("Router", verdict, null, Map.of("route", List.of(2L))));
        assertTrue(original.expectsVariant("none"));
        assertTrue(original.observesVariant("some"));
        for (SaulViolation.Identity other : others) {
            assertTrue(other.isKind(FIELD_MISMATCH));
            assertEquals(original.getAction(), other.getAction());
            assertNotEquals(original, other);
        }
    }

    private static SaulViolation.Identity identity(String kind, Object expected, Object actual) {
        return SaulViolation.Identity.fromVerdict("Router", verdict(kind, List.of(), expected, actual), null);
    }

    private static Map<String, Object> verdict(String kind, List<?> path, Object expected, Object actual) {
        return Map.of("kind", kind, "action", "route", "field_path", path, "expected", expected, "actual", actual);
    }
}
