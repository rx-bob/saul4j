package dev.saul4j.internal.verify;

import dev.saul4j.internal.verify.SymbolicModel.Outcome;
import dev.saul4j.internal.verify.SymbolicModel.Scalar;

import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/** Proves one direct binding obligation at a time over the full representable input domain. */
public final class SymbolicVerifier {
    public enum Status { VERIFIED, COUNTEREXAMPLE, VACUOUS, UNSUPPORTED, TIMEOUT, UNKNOWN, SOLVER_FAILURE }
    public enum Scope { METHOD, CONSTRUCTOR, CLASS }
    public enum Difference { STATUS, REASON, STATE, CLOSURE, COVERAGE }

    public static final class Result {
        private final Status status;
        private final Scope scope;
        private final String action;
        private final String detail;
        private final Difference difference;
        private final Map<String, Object> preState;
        private final List<Object> inputs;
        private final Map<String, InputDomain> inputDomains;
        private final List<String> assumptions;
        private final List<Result> obligations;
        private final Map<String, Object> predictedJava;
        private final Map<String, Object> predictedModel;

        private Result(Status status, Scope scope, String action, String detail, Difference difference,
                       Map<String, Object> preState, List<Object> inputs, Map<String, InputDomain> inputDomains,
                       List<String> assumptions, List<Result> obligations,
                       Map<String, Object> predictedJava, Map<String, Object> predictedModel) {
            this.status = status;
            this.scope = scope;
            this.action = action;
            this.detail = detail;
            this.difference = difference;
            this.preState = Collections.unmodifiableMap(new LinkedHashMap<>(preState));
            this.inputs = List.copyOf(inputs);
            this.inputDomains = Collections.unmodifiableMap(new LinkedHashMap<>(inputDomains));
            this.assumptions = List.copyOf(assumptions);
            this.obligations = List.copyOf(obligations);
            this.predictedJava = Map.copyOf(predictedJava);
            this.predictedModel = Map.copyOf(predictedModel);
        }

        public boolean verified() { return status == Status.VERIFIED; }
        public Status status() { return status; }
        public Scope scope() { return scope; }
        public String action() { return action; }
        public String detail() { return detail; }
        public Difference difference() { return difference; }
        public Map<String, Object> preState() { return preState; }
        public List<Object> inputs() { return inputs; }
        public Map<String, InputDomain> inputDomains() { return inputDomains; }
        public List<String> assumptions() { return assumptions; }
        public List<Result> obligations() { return obligations; }
        public Map<String, Object> predictedJava() { return predictedJava; }
        public Map<String, Object> predictedModel() { return predictedModel; }
        public String solverVersion() { return Smt.VERSION; }
    }

    private final TransitionOracle oracle;
    private final VerificationSubject subject;
    private final ExecutionProfile profile;
    private final String solver;
    private final int timeoutMillis;
    private Map<String, Object> export;

    public SymbolicVerifier(TransitionOracle oracle, String solver, int timeoutMillis) {
        this.oracle = Objects.requireNonNull(oracle);
        this.subject = oracle.subject();
        this.profile = ExecutionProfile.inspect(subject, oracle.description());
        this.solver = Objects.requireNonNull(solver);
        if (timeoutMillis <= 0) throw new IllegalArgumentException("solver timeout must be positive");
        this.timeoutMillis = timeoutMillis;
    }

    public Result method(String action) {
        Objects.requireNonNull(action);
        Map<String, InputDomain> domains = profile.actionDomains(action);
        if (domains == null) throw new IllegalArgumentException("unknown action " + action);
        return prove(Scope.METHOD, action, domains, profile.actionProblems(action));
    }

    public Result constructor() {
        return prove(Scope.CONSTRUCTOR, null, profile.constructorDomains(), profile.constructorProblems());
    }

    public Result verifyClass() {
        List<Result> obligations = new ArrayList<>();
        obligations.add(constructor());
        for (String action : subject.actions().keySet().stream().sorted().collect(Collectors.toList())) obligations.add(method(action));
        Status status = Status.VERIFIED;
        String detail = "All constructor and action obligations discharged over the stated domain";
        if (!profile.classEligible()) {
            status = Status.UNSUPPORTED;
            detail = String.join("; ", profile.classProblems());
        } else {
            for (Result obligation : obligations) {
                if (!obligation.verified()) {
                    status = obligation.status();
                    detail = "Failed " + (obligation.action() == null ? "constructor" : obligation.action())
                            + " obligation: " + obligation.detail();
                    break;
                }
            }
        }
        return new Result(status, Scope.CLASS, null, detail, null, Map.of(), List.of(), Map.of(),
                profile.assumptions(), obligations, Map.of(), Map.of());
    }

    private Result prove(Scope scope, String action, Map<String, InputDomain> domains, List<String> problems) {
        if (!problems.isEmpty()) return status(Status.UNSUPPORTED, scope, action, String.join("; ", problems), domains);
        try {
            if (export == null) export = oracle.exportObligations();
            return new Obligation(scope, action, domains, export).prove();
        } catch (IllegalArgumentException | IllegalStateException | ClassCastException | NullPointerException failure) {
            String detail = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            return status(Status.UNSUPPORTED, scope, action, detail, domains);
        } catch (IOException failure) {
            String message = failure.getMessage();
            Status status = "solver timeout".equals(message) ? Status.TIMEOUT
                    : "solver returned unknown".equals(message) ? Status.UNKNOWN : Status.SOLVER_FAILURE;
            return status(status, scope, action, message, domains);
        }
    }

    private Result status(Status status, Scope scope, String action, String detail, Map<String, InputDomain> domains) {
        return new Result(status, scope, action, detail, null, Map.of(), List.of(), domains,
                assumptions(scope), List.of(), Map.of(), Map.of());
    }

    private List<String> assumptions(Scope scope) {
        List<String> assumptions = new ArrayList<>(profile.assumptions());
        if (scope == Scope.METHOD && export != null) {
            assumptions.add("Projected Java pre-state values represent legal Saul state values.");
            StringJoiner names = new StringJoiner(", ");
            for (Object entry : (List<?>) export.get("invariants")) {
                names.add((String) ((Map<?, ?>) entry).get("name"));
            }
            if (names.length() != 0) assumptions.add("Saul pre-state invariants hold (" + names + ").");
        }
        return assumptions;
    }

    private final class Obligation {
        private final Scope scope;
        private final String action;
        private final Map<String, InputDomain> domains;
        private final SymbolicModel model;
        private final Smt smt = new Smt();
        private final Map<String, Field> projected = new LinkedHashMap<>();
        private final Map<String, Map<?, ?>> projectedTypes = new LinkedHashMap<>();
        private final Map<Field, Scalar> inputFields = new LinkedHashMap<>();
        private final List<Scalar> inputs = new ArrayList<>();

        Obligation(Scope scope, String action, Map<String, InputDomain> domains, Map<String, Object> document) {
            this.scope = scope;
            this.action = action;
            this.domains = domains;
            model = new SymbolicModel(document, smt, oracle.backend());
            for (Object member : (List<?>) document.get("state")) {
                Map<?, ?> declaration = (Map<?, ?>) member;
                String name = (String) declaration.get("name");
                projected.put(name, Objects.requireNonNull(subject.projectedFields().get(name)));
                projectedTypes.put(name, (Map<?, ?>) declaration.get("type"));
            }
        }

        Result prove() throws IOException {
            Map<Field, String> javaPre = new LinkedHashMap<>();
            Map<String, Scalar> modelPre = new LinkedHashMap<>();
            for (Field field : profile.concreteFields()) {
                if (scope == Scope.CONSTRUCTOR) {
                    // JVM allocation zeroes every primitive field before construction.
                    javaPre.put(field, "0");
                } else {
                    Scalar value = variable(InputDomain.primitive(field.getType()));
                    inputFields.put(field, value);
                    javaPre.put(field, stackValue(value));
                }
            }
            if (scope == Scope.METHOD) {
                projected.forEach((name, field) -> modelPre.put(name, inputFields.get(field)));
                smt.assume(smt.and(validState(modelPre), model.invariant(modelPre)));
            }
            for (InputDomain domain : domains.values()) inputs.add(variable(domain));

            if (!smt.check(solver, timeoutMillis, "true", false).satisfiable) {
                return status(Status.VACUOUS, scope, action, "No values satisfy the admitted precondition", domains);
            }
            List<Outcome> modelExits = model.outcomes(action, modelPre, inputs);
            List<SymbolicBytecode.Exit> javaExits = new SymbolicBytecode(smt, profile, subject, action).execute(javaPre, inputs);
            String difference = smt.variable("Int");
            String expectedExit = smt.variable("Int");
            String actualExit = smt.variable("Int");
            List<String> failing = new ArrayList<>();
            for (int i = 0; i < modelExits.size(); i++) {
                Outcome expected = modelExits.get(i);
                for (int j = 0; j < javaExits.size(); j++) {
                    SymbolicBytecode.Exit actual = javaExits.get(j);
                    String selected = smt.and(expected.path, actual.path, equal(expectedExit, i), equal(actualExit, j));
                    compare(expected, actual, selected, difference, failing);
                }
            }
            String modelCoverage = smt.or(modelExits.stream().map(exit -> exit.path).collect(Collectors.toList()));
            String javaCoverage = smt.or(javaExits.stream().map(exit -> exit.path).collect(Collectors.toList()));
            add(failing, difference, Difference.COVERAGE, smt.not(smt.and(modelCoverage, javaCoverage)));
            Map<String, Scalar> expectedFields = observeModelFields(modelExits);
            Map<String, Scalar> actualFields = observeJavaFields(javaExits);
            Smt.Answer answer = smt.check(solver, timeoutMillis, smt.or(failing), true);
            if (!answer.satisfiable) {
                String claim = scope == Scope.CONSTRUCTOR ? "Constructor obligation discharged"
                        : "Conditional method obligation discharged";
                return status(Status.VERIFIED, scope, action, claim, domains);
            }

            Difference kind = Difference.values()[index(answer, difference)];
            Map<String, Object> before = new LinkedHashMap<>();
            inputFields.forEach((field, value) -> before.put(ExecutionProfile.fieldId(field), answer.values.get(value.term)));
            List<Object> args = new ArrayList<>();
            for (Scalar value : inputs) args.add(answer.values.get(value.term));
            Map<String, Object> predictedModel = Map.of();
            Map<String, Object> predictedJava = Map.of();
            if (kind != Difference.COVERAGE) {
                Outcome expected = modelExits.get(index(answer, expectedExit));
                SymbolicBytecode.Exit actual = javaExits.get(index(answer, actualExit));
                predictedModel = prediction(expected.accepted ? "accepted" : "rejected", expected.reason, expectedFields, answer);
                predictedJava = prediction(actual.status, actual.reason, actualFields, answer);
            }
            return new Result(Status.COUNTEREXAMPLE, scope, action, message(kind), kind, before, args, domains,
                    assumptions(scope), List.of(), predictedJava, predictedModel);
        }

        private void compare(Outcome expected, SymbolicBytecode.Exit actual, String selected, String discriminator,
                             List<String> failing) {
            String expectedStatus = expected.accepted ? "accepted" : "rejected";
            if (!expectedStatus.equals(actual.status)) {
                add(failing, discriminator, Difference.STATUS, selected);
                return;
            }
            if (!Objects.equals(expected.reason, actual.reason)) {
                add(failing, discriminator, Difference.REASON, selected);
                return;
            }
            if (scope == Scope.CONSTRUCTOR && !expected.accepted) return;
            Map<String, Scalar> observed = project(actual);
            List<String> matches = new ArrayList<>();
            observed.forEach((name, value) -> matches.add(smt.term("Bool", "=",
                    expected.state.get(name).term, value.term)));
            String same = smt.and(matches.toArray(new String[0]));
            add(failing, discriminator, Difference.STATE, smt.and(selected, smt.not(same)));
            String closure = smt.and(validState(observed), model.invariant(observed));
            add(failing, discriminator, Difference.CLOSURE, smt.and(selected, same, smt.not(closure)));
        }

        private void add(List<String> terms, String discriminator, Difference kind, String condition) {
            terms.add(smt.and(condition, equal(discriminator, kind.ordinal())));
        }

        private Scalar variable(InputDomain domain) {
            String sort = domain.booleanDomain() ? "Bool" : "Int";
            String variable = smt.variable(sort);
            if (!domain.booleanDomain()) smt.assume(bounds(variable, domain.minimum(), domain.maximum()));
            return new Scalar(sort, variable);
        }

        private String stackValue(Scalar value) {
            return value.sort.equals("Bool") ? smt.term("Int", "ite", value.term, "1", "0") : value.term;
        }

        private String bounds(String term, Object lower, Object upper) {
            String min = lower == null ? "true" : smt.term("Bool", ">=", term, Smt.integer(lower));
            String max = upper == null ? "true" : smt.term("Bool", "<=", term, Smt.integer(upper));
            return smt.and(min, max);
        }

        private String validState(Map<String, Scalar> state) {
            List<String> ranges = new ArrayList<>();
            projectedTypes.forEach((name, type) -> {
                Object lower = type.get("lower");
                if (lower == null && "nat".equals(type.get("kind"))) lower = "0";
                ranges.add(bounds(state.get(name).term, lower, type.get("upper")));
            });
            return smt.and(ranges.toArray(new String[0]));
        }

        private Map<String, Scalar> project(SymbolicBytecode.Exit exit) {
            Map<String, Scalar> values = new LinkedHashMap<>();
            projected.forEach((name, field) -> {
                String term = Objects.requireNonNull(exit.fields.get(field), "missing projected field " + name);
                boolean bool = field.getType() == boolean.class;
                values.put(name, bool ? new Scalar("Bool", equal(term, 1)) : new Scalar("Int", term));
            });
            return values;
        }

        private Map<String, Scalar> observeModelFields(List<Outcome> exits) {
            List<String> paths = new ArrayList<>();
            List<Map<String, Scalar>> states = new ArrayList<>();
            for (Outcome exit : exits) {
                paths.add(exit.path);
                states.add(exit.state);
            }
            return observeFields(paths, states);
        }

        private Map<String, Scalar> observeJavaFields(List<SymbolicBytecode.Exit> exits) {
            List<String> paths = new ArrayList<>();
            List<Map<String, Scalar>> states = new ArrayList<>();
            for (SymbolicBytecode.Exit exit : exits) {
                paths.add(exit.path);
                states.add(project(exit));
            }
            return observeFields(paths, states);
        }

        private Map<String, Scalar> observeFields(List<String> paths, List<Map<String, Scalar>> states) {
            Map<String, Scalar> observed = new LinkedHashMap<>();
            projected.forEach((name, field) -> {
                boolean bool = field.getType() == boolean.class;
                String sort = bool ? "Bool" : "Int";
                String value = bool ? "false" : "0";
                for (int i = paths.size() - 1; i >= 0; i--) {
                    Scalar candidate = states.get(i).get(name);
                    if (candidate != null) value = smt.term(sort, "ite", paths.get(i), candidate.term, value);
                }
                String variable = smt.variable(sort);
                smt.assume(smt.term("Bool", "=", variable, value));
                observed.put(name, new Scalar(sort, variable));
            });
            return observed;
        }

        private String equal(String variable, int value) {
            return smt.term("Bool", "=", variable, Smt.integer(value));
        }

        private Map<String, Object> prediction(String status, String reason, Map<String, Scalar> fields, Smt.Answer answer) {
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", status);
            if (reason != null) outcome.put("reason", reason);
            if ("accepted".equals(status) || scope == Scope.METHOD && "rejected".equals(status)) {
                Map<String, Object> state = new LinkedHashMap<>();
                fields.forEach((name, value) -> state.put(name, answer.values.get(value.term)));
                outcome.put("state", Map.copyOf(state));
            }
            return outcome;
        }
    }

    private static int index(Smt.Answer answer, String variable) {
        return ((BigInteger) answer.values.get(variable)).intValueExact();
    }

    private static String message(Difference kind) {
        switch (kind) {
            case STATUS: return "Acceptance or rejection differs";
            case REASON: return "Rejection reason differs";
            case STATE: return "Projected successor state differs";
            case CLOSURE: return "Successor violates state representation or invariant";
            case COVERAGE: return "Admitted input has an unmodeled outcome";
            default: throw new AssertionError(kind);
        }
    }
}
