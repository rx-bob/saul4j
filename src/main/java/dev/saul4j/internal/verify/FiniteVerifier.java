package dev.saul4j.internal.verify;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Breadth-first exploration of a closed Java subject and its native model. */
public final class FiniteVerifier {
    public enum Status { VERIFIED, BOUNDED, INCOMPLETE, MISMATCH, UNSUPPORTED }

    private FiniteVerifier() {}

    public static Result verify(TransitionOracle oracle, ExecutionProfile profile) {
        if (!profile.appliesTo(oracle.subject(), oracle.description())) {
            throw new IllegalArgumentException("Execution profile belongs to a different verification subject or machine description");
        }
        return new Exploration(oracle, profile).verify();
    }

    private static final class Exploration {
        private final TransitionOracle oracle;
        private final ExecutionProfile profile;
        private final Deque<Node> frontier = new ArrayDeque<>();
        private final Set<StatePair> visited = new HashSet<>();
        private long checkedInitializations;
        private long checkedActions;

        Exploration(TransitionOracle oracle, ExecutionProfile profile) {
            this.oracle = oracle;
            this.profile = profile;
        }

        Result verify() {
            if (!profile.classEligible()) return result(Status.UNSUPPORTED, null, null, profile.classProblems());
            List<String> actions = new ArrayList<>(oracle.subject().actions().keySet());
            actions.sort(String::compareTo);
            var domains = new LinkedHashMap<String, Map<String, InputDomain>>();
            domains.put("", profile.constructorDomains());
            for (String action : actions) domains.put(action, profile.actionDomains(action));
            for (var operation : domains.entrySet()) {
                for (var parameter : operation.getValue().entrySet()) {
                    if (!parameter.getValue().fullModelDomain()) {
                        String name = operation.getKey().isEmpty() ? "initialization" : operation.getKey();
                        return result(Status.UNSUPPORTED, null, null, List.of(
                                "Finite exploration requires a complete finite domain for " + name + "." + parameter.getKey()));
                    }
                }
            }

            var roots = new Tuples(domains.get(""));
            for (List<?> args = roots.next(); args != null; args = roots.next()) {
                try (TransitionOracle.Replay replay = oracle.newReplay()) {
                    var comparison = replay.initialize(args);
                    checkedInitializations++;
                    Node root = new Node(null, null, args);
                    if (!comparison.matched()) return result(Status.MISMATCH, root, comparison, List.of());
                    if (comparison.accepted()) enqueue(root, replay, comparison);
                }
            }

            while (!frontier.isEmpty()) {
                Node parent = frontier.removeFirst();
                for (String action : actions) {
                    var inputs = new Tuples(domains.get(action));
                    for (List<?> args = inputs.next(); args != null; args = inputs.next()) {
                        Node child = new Node(parent, new Edge(action, args), parent.initArgs);
                        try (TransitionOracle.Replay replay = oracle.newReplay()) {
                            materialize(replay, parent);
                            var comparison = replay.step(action, args);
                            checkedActions++;
                            if (!comparison.matched()) return result(Status.MISMATCH, child, comparison, List.of());
                            enqueue(child, replay, comparison);
                        }
                    }
                }
            }
            return result(Status.VERIFIED, null, null, List.of());
        }

        private void enqueue(Node node, TransitionOracle.Replay replay, TransitionOracle.Result outcome) {
            List<Object> javaState = new ArrayList<>();
            for (Field field : profile.concreteFields()) {
                try {
                    javaState.add(field.get(replay.subject()));
                } catch (IllegalAccessException failure) {
                    throw new IllegalStateException("Cannot read concrete state field " + field, failure);
                }
            }
            StatePair pair = new StatePair(List.copyOf(javaState), outcome.modelState());
            if (visited.add(pair)) frontier.addLast(node);
        }

        private static void materialize(TransitionOracle.Replay replay, Node node) {
            var init = replay.initialize(node.initArgs);
            if (!init.matched() || !init.accepted()) {
                throw new IllegalStateException("Previously matched initialization diverged during materialization");
            }
            for (Edge edge : node.path()) {
                if (!replay.step(edge.name, edge.args).matched()) {
                    throw new IllegalStateException("Previously matched action diverged during materialization: " + edge.name);
                }
            }
        }

        private Result result(Status status, Node witness, TransitionOracle.Result failure, List<String> diagnostics) {
            return new Result(status, witness == null ? null : witness.trace(), failure, visited.size(),
                    checkedInitializations, checkedActions, diagnostics, oracle.machine(), oracle.contractId(),
                    oracle.subject().subjectType().getName());
        }
    }

    /** Odometer over ordered parameters, with the last parameter varying fastest. */
    private static final class Tuples {
        private final List<InputDomain> domains;
        private final List<Object> values = new ArrayList<>();
        private boolean exhausted;

        Tuples(Map<String, InputDomain> parameters) {
            domains = List.copyOf(parameters.values());
            for (InputDomain domain : domains) values.add(first(domain));
        }

        List<?> next() {
            if (exhausted) return null;
            List<?> tuple = List.copyOf(values);
            for (int i = values.size() - 1; i >= 0; i--) {
                InputDomain domain = domains.get(i);
                Object value = values.get(i);
                if (domain.booleanDomain() && Boolean.FALSE.equals(value)) {
                    values.set(i, true);
                    return tuple;
                }
                if (!domain.booleanDomain() && !domain.maximum().equals(value)) {
                    values.set(i, ((BigInteger) value).add(BigInteger.ONE));
                    return tuple;
                }
                values.set(i, first(domain));
            }
            exhausted = true;
            return tuple;
        }

        private static Object first(InputDomain domain) {
            return domain.booleanDomain() ? Boolean.FALSE : domain.minimum();
        }
    }

    private static final class StatePair {
        private final List<Object> javaState;
        private final Map<String, Object> modelState;

        StatePair(List<Object> javaState, Map<String, Object> modelState) {
            this.javaState = javaState;
            this.modelState = modelState;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof StatePair)) return false;
            StatePair pair = (StatePair) other;
            return javaState.equals(pair.javaState) && modelState.equals(pair.modelState);
        }

        @Override public int hashCode() {
            return 31 * javaState.hashCode() + modelState.hashCode();
        }
    }

    private static final class Edge {
        private final String name;
        private final List<?> args;

        Edge(String name, List<?> args) {
            this.name = name;
            this.args = args;
        }

        Map<String, Object> step() {
            return Map.of("action", Map.of("name", name, "args", args));
        }
    }

    private static final class Node {
        private final Node parent;
        private final Edge incoming;
        private final List<?> initArgs;

        Node(Node parent, Edge incoming, List<?> initArgs) {
            this.parent = parent;
            this.incoming = incoming;
            this.initArgs = initArgs;
        }

        Deque<Edge> path() {
            Deque<Edge> steps = new ArrayDeque<>();
            for (Node node = this; node.incoming != null; node = node.parent) steps.addFirst(node.incoming);
            return steps;
        }

        Map<String, Object> trace() {
            List<Map<String, Object>> steps = new ArrayList<>();
            for (Edge edge : path()) steps.add(edge.step());
            return Map.of("init_args", initArgs, "steps", List.copyOf(steps));
        }
    }

    public static final class Result {
        private final Status status;
        private final Map<String, Object> trace;
        private final TransitionOracle.Result failure;
        private final int visitedStates;
        private final long checkedInitializations;
        private final long checkedActions;
        private final List<String> diagnostics;
        private final String machine;
        private final String contractId;
        private final String subjectClass;

        private Result(Status status, Map<String, Object> trace, TransitionOracle.Result failure,
                       int visitedStates, long checkedInitializations, long checkedActions,
                       List<String> diagnostics, String machine, String contractId, String subjectClass) {
            this.status = status;
            this.trace = trace;
            this.failure = failure;
            this.visitedStates = visitedStates;
            this.checkedInitializations = checkedInitializations;
            this.checkedActions = checkedActions;
            this.diagnostics = List.copyOf(diagnostics);
            this.machine = machine;
            this.contractId = contractId;
            this.subjectClass = subjectClass;
        }

        public Status status() { return status; }
        public Map<String, Object> trace() { return trace; }
        public TransitionOracle.Result failure() { return failure; }
        public int visitedStates() { return visitedStates; }
        public long checkedInitializations() { return checkedInitializations; }
        public long checkedActions() { return checkedActions; }
        public boolean frontierClosed() { return status == Status.VERIFIED || status == Status.BOUNDED; }
        public List<String> diagnostics() { return diagnostics; }
        public String machine() { return machine; }
        public String contractId() { return contractId; }
        public String subjectClass() { return subjectClass; }
    }
}
