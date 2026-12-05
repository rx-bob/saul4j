package dev.saul4j.internal;

import dev.saul4j.SaulContract;
import dev.saul4j.SaulContract.Rejection;
import dev.saul4j.SaulContract.RejectionSource;
import dev.saul4j.SaulRejectionCode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RejectionMappings {
    private final Map<String, List<Rejection>> rules = new HashMap<>();

    public RejectionMappings(Class<?> bindingType, Set<String> actions) {
        SaulContract contract = bindingType.getAnnotation(SaulContract.class);
        if (contract == null) return;
        for (Rejection rule : contract.rejections()) {
            String action = rule.action();
            String operation = action.isEmpty() ? "initialization" : "action '" + action + "'";
            if (!action.isEmpty() && !actions.contains(action)) {
                throw new IllegalArgumentException("Rejection mapping refers to unknown " + operation);
            }
            if (rule.reason().isBlank()) {
                throw new IllegalArgumentException("Empty Saul rejection reason for " + operation);
            }
            if (rule.source() == RejectionSource.EXCEPTION) {
                if (rule.exception() == Throwable.class) {
                    throw new IllegalArgumentException("Rejection mapping requires an exception type for " + operation);
                }
                if (!rule.code().isEmpty() && !SaulRejectionCode.class.isAssignableFrom(rule.exception())) {
                    throw new IllegalArgumentException("Coded rejection exception must implement SaulRejectionCode for " + operation);
                }
            } else if (rule.exception() != Throwable.class || !rule.code().isEmpty()) {
                throw new IllegalArgumentException("Invalid return rejection mapping for " + operation);
            }
            List<Rejection> operationRules = rules.computeIfAbsent(action, ignored -> new ArrayList<>());
            for (Rejection previous : operationRules) {
                if (overlaps(previous, rule)) {
                    throw new IllegalArgumentException("Ambiguous Saul rejection mapping for " + operation);
                }
            }
            operationRules.add(rule);
        }
    }

    private static boolean overlaps(Rejection left, Rejection right) {
        if (left.source() != right.source()) return false;
        if (left.source() != RejectionSource.EXCEPTION) return true;
        boolean sharedType = left.exception().isAssignableFrom(right.exception())
                || right.exception().isAssignableFrom(left.exception());
        return sharedType && (left.code().isEmpty() || right.code().isEmpty() || left.code().equals(right.code()));
    }

    public String exceptionReason(String action, Throwable failure) {
        for (Rejection rule : rules.getOrDefault(action, List.of())) {
            if (rule.source() != RejectionSource.EXCEPTION || !rule.exception().isInstance(failure)) continue;
            if (rule.code().isEmpty() || rule.code().equals(((SaulRejectionCode) failure).rejectionCode())) {
                return rule.reason();
            }
        }
        return null;
    }

    public String returnReason(String action, RejectionSource source) {
        for (Rejection rule : rules.getOrDefault(action, List.of())) {
            if (rule.source() == source) return rule.reason();
        }
        return null;
    }
}
