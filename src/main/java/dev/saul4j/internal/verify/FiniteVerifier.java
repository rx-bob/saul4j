package dev.saul4j.internal.verify;

import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.JsonCodec;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Breadth-first exploration of a closed Java subject and its native model. */
public final class FiniteVerifier {
    public enum Status { VERIFIED, BOUNDED, INCOMPLETE, MISMATCH, UNSUPPORTED }

    private FiniteVerifier() {}

    public static Result verify(TransitionOracle oracle, ExecutionProfile profile) {
        return verify(oracle, profile, Options.defaults());
    }

    public static Result verify(TransitionOracle oracle, ExecutionProfile profile, Options options) {
        return exploration(oracle, profile, options).verify();
    }

    /** Computes the live domain identity without enumerating any inputs. */
    public static Map<String, Map<String, Map<String, Object>>> domains(
            TransitionOracle oracle, ExecutionProfile profile, Options options) {
        Exploration exploration = exploration(oracle, profile, options);
        exploration.prepareDomains();
        return Collections.unmodifiableMap(new LinkedHashMap<>(exploration.domainReport));
    }

    private static Exploration exploration(TransitionOracle oracle, ExecutionProfile profile, Options options) {
        if (!profile.appliesTo(oracle.subject(), oracle.description())) {
            throw new IllegalArgumentException("Execution profile belongs to a different verification subject or machine description");
        }
        return new Exploration(oracle, profile, options);
    }

    private static final class Exploration {
        private final TransitionOracle oracle;
        private final ExecutionProfile profile;
        private final NativeBackend backend;
        private long frontier;
        private int visitedStates;
        private final Options options;
        private final Map<String, Map<String, Map<String, Object>>> domainReport = new LinkedHashMap<>();
        private final List<String> domainProblems = new ArrayList<>();
        private long checkedInitializations;
        private long checkedActions;
        private long workUsed;
        private boolean restricted;

        Exploration(TransitionOracle oracle, ExecutionProfile profile, Options options) {
            this.oracle = oracle;
            this.backend = oracle.backend();
            this.profile = profile;
            this.options = Objects.requireNonNull(options);
        }

        private Map<String, List<Range>> prepareDomains() {
            List<String> actions = new ArrayList<>(oracle.subject().actions().keySet());
            actions.sort(String::compareTo);
            Map<String, Map<String, InputDomain>> legalDomains = new LinkedHashMap<>();
            legalDomains.put("", profile.constructorDomains());
            for (String action : actions) legalDomains.put(action, profile.actionDomains(action));
            Map<String, List<Range>> domains = new LinkedHashMap<>();
            Set<Parameter> unused = new HashSet<>(options.restrictions.keySet());
            for (var operation : legalDomains.entrySet()) {
                List<Range> ranges = new ArrayList<>();
                Map<String, Map<String, Object>> parameterReport = new LinkedHashMap<>();
                for (var parameter : operation.getValue().entrySet()) {
                    Parameter key = new Parameter(operation.getKey(), parameter.getKey());
                    InputDomain legal = parameter.getValue();
                    Range defaultRange = Range.of(legal);
                    Range requested = options.restrictions.get(key);
                    Range enumerated = requested == null ? defaultRange : requested;
                    unused.remove(key);
                    if (requested != null && (!legal.contains(requested.minimum)
                            || !legal.contains(requested.maximum))) {
                        throw new IllegalArgumentException("Restriction outside the legal domain for " + key);
                    }
                    if (requested == null && !legal.fullModelDomain()) {
                        domainProblems.add("Finite exploration requires a complete finite domain or a restriction for " + key);
                    }
                    boolean complete = legal.fullModelDomain() && enumerated.sameAs(defaultRange);
                    restricted |= !complete;
                    ranges.add(enumerated);
                    parameterReport.put(parameter.getKey(), Map.of("javaType", legal.javaType().getTypeName(),
                            "representable", defaultRange.report(), "enumerated", enumerated.report(),
                            "completeModelDomain", complete));
                }
                domains.put(operation.getKey(), ranges);
                domainReport.put(operation.getKey(), Collections.unmodifiableMap(parameterReport));
            }
            if (!unused.isEmpty()) throw new IllegalArgumentException("Unknown restricted parameters " + unused);
            return domains;
        }

        Result verify() {
            if (!profile.classEligible()) return result(Status.UNSUPPORTED, null, null, profile.classProblems());
            Map<String, List<Range>> domains = prepareDomains();
            if (!domainProblems.isEmpty()) return result(Status.UNSUPPORTED, null, null, domainProblems);
            frontier = backend.frontierStart(options.maxStates, options.maxWork);
            if (frontier == 0) throw new IllegalStateException("libsaul could not allocate a finite frontier");
            try {
                try (var roots = new Tuples(backend, domains.get(""))) {
                    for (List<?> args = roots.next(); args != null; args = roots.next()) {
                        if (!reserveWork(1)) return limit("Work limit reached with pending initialization");
                        try (TransitionOracle.Replay replay = oracle.newReplay()) {
                            var comparison = replay.initialize(args);
                            checkedInitializations++;
                            Node root = new Node(null, null, args);
                            if (!comparison.matched()) return result(Status.MISMATCH, root, comparison, List.of());
                            if (comparison.accepted() && !enqueue(-1, args, replay, comparison)) {
                                return limit("State limit reached with an unexpanded initial state");
                            }
                        }
                    }
                }
                long id;
                while ((id = backend.frontierNext(frontier)) >= 0) {
                    Node parent = path(id);
                    for (var operation : domains.entrySet()) {
                        String action = operation.getKey();
                        if (action.isEmpty()) continue;
                        try (var inputs = new Tuples(backend, operation.getValue())) {
                            for (List<?> args = inputs.next(); args != null; args = inputs.next()) {
                                if (!reserveWork(parent.depth + 2L)) return limit("Work limit reached with a pending action");
                                Node child = new Node(parent, new Edge(action, args), parent.initArgs);
                                try (TransitionOracle.Replay replay = oracle.newReplay()) {
                                    materialize(replay, parent);
                                    var comparison = replay.step(action, args);
                                    checkedActions++;
                                    if (!comparison.matched()) return result(Status.MISMATCH, child, comparison, List.of());
                                    if (!enqueue(id, Map.of("name", action, "args", args), replay, comparison)) {
                                        return limit("State limit reached with an unexpanded successor");
                                    }
                                }
                            }
                        }
                    }
                }
                return result(restricted ? Status.BOUNDED : Status.VERIFIED, null, null, List.of());
            } finally {
                backend.frontierFree(frontier);
                frontier = 0;
            }
        }

        private boolean reserveWork(long amount) {
            if (!backend.frontierReserve(frontier, amount)) return false;
            workUsed += amount;
            return true;
        }

        private Result limit(String diagnostic) {
            return result(Status.INCOMPLETE, null, null, List.of(diagnostic));
        }

        private boolean enqueue(long parent, Object input, TransitionOracle.Replay replay, TransitionOracle.Result outcome) {
            List<Object> javaState = new ArrayList<>();
            for (Field field : profile.concreteFields()) {
                try {
                    Object value = field.get(replay.subject());
                    javaState.add(value instanceof Character ? (int) (Character) value : value);
                } catch (IllegalAccessException failure) {
                    throw new IllegalStateException("Cannot read concrete state field " + field, failure);
                }
            }
            Object decoded = JsonCodec.parse(backend.frontierVisit(frontier, parent, JsonCodec.write(input),
                    JsonCodec.write(outcome.modelState()), JsonCodec.write(javaState)));
            if (!(decoded instanceof Map<?, ?>)) throw new IllegalStateException("Malformed frontier visit: " + decoded);
            Map<?, ?> reply = (Map<?, ?>) decoded;
            if (!Boolean.TRUE.equals(reply.get("ok"))) throw new IllegalStateException("Native frontier visit: " + reply);
            String kind = (String) reply.get("kind");
            if ("limit".equals(kind)) return false;
            if ("inserted".equals(kind)) visitedStates++;
            else if (!"duplicate".equals(kind)) throw new IllegalStateException("Unknown frontier result: " + reply);
            return true;
        }

        private Node path(long id) {
            Object decoded = JsonCodec.parse(backend.frontierPath(frontier, id));
            if (!(decoded instanceof List<?>) || ((List<?>) decoded).isEmpty()) {
                throw new IllegalStateException("Malformed frontier path: " + decoded);
            }
            List<?> parts = (List<?>) decoded;
            List<?> init = numericArguments((List<?>) parts.get(0));
            Node node = new Node(null, null, init);
            for (int i = 1; i < parts.size(); i++) {
                Map<?, ?> action = (Map<?, ?>) parts.get(i);
                node = new Node(node, new Edge((String) action.get("name"), numericArguments((List<?>) action.get("args"))), init);
            }
            return node;
        }

        private static List<?> numericArguments(List<?> values) {
            List<Object> result = new ArrayList<>();
            for (Object value : values) result.add(value instanceof Long ? BigInteger.valueOf((Long) value) : value);
            return List.copyOf(result);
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
            return new Result(status, witness == null ? null : witness.trace(), failure, visitedStates,
                    checkedInitializations, checkedActions, diagnostics, oracle.machine(), oracle.contractId(),
                    oracle.subject().subjectType().getName(), workUsed, options, domainReport);
        }
    }

    /** Lazy native product iterator; each run owns and closes its handle. */
    private static final class Tuples implements AutoCloseable {
        private final NativeBackend backend;
        private long handle;

        Tuples(NativeBackend backend, List<Range> parameters) {
            this.backend = backend;
            List<Map<String, Object>> domains = new ArrayList<>();
            for (Range range : parameters) {
                boolean bool = range.minimum instanceof Boolean;
                domains.add(Map.of("type", bool ? "bool" : "int",
                        "min", bool ? range.minimum : range.minimum.toString(),
                        "max", bool ? range.maximum : range.maximum.toString()));
            }
            handle = backend.finiteTuplesStart(JsonCodec.write(domains));
            if (handle == 0) throw new IllegalStateException("libsaul could not start finite tuple enumeration");
        }

        List<?> next() {
            Object decoded = JsonCodec.parse(backend.finiteTuplesNext(handle));
            if (!(decoded instanceof Map<?, ?>)) throw new IllegalStateException("Malformed tuple reply: " + decoded);
            Map<?, ?> reply = (Map<?, ?>) decoded;
            if (!Boolean.TRUE.equals(reply.get("ok"))) throw new IllegalStateException("Native tuple enumeration: " + reply);
            if (Boolean.TRUE.equals(reply.get("done"))) return null;
            if (!Boolean.FALSE.equals(reply.get("done")) || !(reply.get("values") instanceof List<?>)) {
                throw new IllegalStateException("Malformed tuple reply: " + reply);
            }
            return Exploration.numericArguments((List<?>) reply.get("values"));
        }

        @Override public void close() {
            if (handle != 0) { backend.finiteTuplesFree(handle); handle = 0; }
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
        private final int depth;

        Node(Node parent, Edge incoming, List<?> initArgs) {
            this.parent = parent;
            this.incoming = incoming;
            this.initArgs = initArgs;
            this.depth = parent == null ? 0 : parent.depth + 1;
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

    private static final class Parameter {
        final String operation;
        final String name;

        Parameter(String operation, String name) {
            this.operation = Objects.requireNonNull(operation);
            this.name = Objects.requireNonNull(name);
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Parameter)) return false;
            Parameter parameter = (Parameter) other;
            return operation.equals(parameter.operation) && name.equals(parameter.name);
        }

        @Override public int hashCode() { return Objects.hash(operation, name); }
        @Override public String toString() { return (operation.isEmpty() ? "initialization" : operation) + "." + name; }
    }

    private static final class Range {
        final Object minimum;
        final Object maximum;

        Range(Object minimum, Object maximum) {
            this.minimum = minimum;
            this.maximum = maximum;
        }

        static Range of(InputDomain domain) {
            return domain.booleanDomain() ? new Range(false, true) : new Range(domain.minimum(), domain.maximum());
        }

        boolean sameAs(Range other) {
            return minimum.equals(other.minimum) && maximum.equals(other.maximum);
        }

        Map<String, Object> report() { return Map.of("minimum", minimum, "maximum", maximum); }
    }

    public static final class Options {
        private final int maxStates;
        private final long maxWork;
        private final Map<Parameter, Range> restrictions;

        private Options(int maxStates, long maxWork, Map<Parameter, Range> restrictions) {
            if (maxStates < 0 || maxWork < 0) throw new IllegalArgumentException("Finite limits must be nonnegative");
            this.maxStates = maxStates;
            this.maxWork = maxWork;
            this.restrictions = Map.copyOf(restrictions);
        }

        public static Options defaults() { return new Options(10_000, 100_000, Map.of()); }

        public Options limits(int states, long work) { return new Options(states, work, restrictions); }

        /** Restricts a numeric argument. Use an empty action name for initialization. */
        public Options restrictRange(String action, String parameter, BigInteger minimum, BigInteger maximum) {
            if (minimum.compareTo(maximum) > 0) throw new IllegalArgumentException("Restriction minimum exceeds maximum");
            return restrict(action, parameter, new Range(minimum, maximum));
        }

        /** Restricts a boolean argument. Use an empty action name for initialization. */
        public Options restrictBoolean(String action, String parameter, boolean value) {
            return restrict(action, parameter, new Range(value, value));
        }

        private Options restrict(String action, String parameter, Range range) {
            Map<Parameter, Range> selected = new LinkedHashMap<>(restrictions);
            selected.put(new Parameter(action, parameter), range);
            return new Options(maxStates, maxWork, selected);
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
        private final long workUsed;
        private final int maxStates;
        private final long maxWork;
        private final Map<String, Map<String, Map<String, Object>>> domains;

        private Result(Status status, Map<String, Object> trace, TransitionOracle.Result failure,
                       int visitedStates, long checkedInitializations, long checkedActions,
                       List<String> diagnostics, String machine, String contractId, String subjectClass,
                       long workUsed, Options options, Map<String, Map<String, Map<String, Object>>> domains) {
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
            this.workUsed = workUsed;
            this.maxStates = options.maxStates;
            this.maxWork = options.maxWork;
            this.domains = Collections.unmodifiableMap(new LinkedHashMap<>(domains));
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
        public long workUsed() { return workUsed; }
        public int maxStates() { return maxStates; }
        public long maxWork() { return maxWork; }
        public Map<String, Map<String, Map<String, Object>>> domains() { return domains; }
    }
}
