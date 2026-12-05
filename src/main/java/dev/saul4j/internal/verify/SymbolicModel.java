package dev.saul4j.internal.verify;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Interprets verified native IR over SMT integers and booleans. */
final class SymbolicModel {
    static final class Scalar {
        final String sort, term;
        Scalar(String sort, String term) { this.sort = sort; this.term = term; }
    }
    static final class Outcome {
        final String path, reason;
        final boolean accepted;
        final Map<String, Scalar> state;
        Outcome(String path, boolean accepted, String reason, Map<String, Scalar> state) {
            this.path = path;
            this.accepted = accepted;
            this.reason = reason;
            this.state = state;
        }
    }

    private static final class Variant {
        final String name;
        final List<?> arguments;
        Variant(String name, List<?> arguments) { this.name = name; this.arguments = arguments; }
    }
    private static final class Choice {
        final String condition;
        final Object yes, no;
        Choice(String condition, Object yes, Object no) { this.condition = condition; this.yes = yes; this.no = no; }
    }

    private final Map<?, ?> document;
    private final Smt smt;

    SymbolicModel(Map<?, ?> document, Smt smt) {
        this.document = document;
        this.smt = smt;
        if (!Boolean.TRUE.equals(document.get("ok")) || !"1".equals(String.valueOf(document.get("version")))) {
            throw new IllegalArgumentException("unsupported native obligations: " + document);
        }
    }

    List<Outcome> outcomes(String action, Map<String, Scalar> pre, List<Scalar> inputs) {
        Object result;
        if (action == null) {
            result = invoke(map(document.get("init")), inputs);
        } else {
            String constructor = null;
            for (Object entry : list(document.get("actions"))) {
                Map<?, ?> candidate = map(entry);
                if (action.equals(name(candidate))) {
                    constructor = (String) candidate.get("constructor");
                    break;
                }
            }
            if (constructor == null) throw unsupported("unknown action " + action);
            result = invoke(map(document.get("step")), List.of(pre, new Variant(constructor, inputs)));
        }
        List<Outcome> leaves = new ArrayList<>();
        outcomes(result, "true", pre, leaves);
        return leaves;
    }

    private void outcomes(Object value, String path, Map<String, Scalar> pre, List<Outcome> leaves) {
        if (value instanceof Choice) {
            Choice c = (Choice) value;
            outcomes(c.yes, smt.and(path, c.condition), pre, leaves);
            outcomes(c.no, smt.and(path, smt.not(c.condition)), pre, leaves);
            return;
        }
        Variant result = (Variant) value;
        boolean accepted = result.name.equals("StepResult.accepted");
        if (!accepted && !result.name.equals("StepResult.rejected")) throw unsupported(result.name);
        String reason = accepted ? null : (String) result.arguments.get(0);
        Object state = accepted ? result.arguments.get(0) : result.arguments.size() == 2 ? result.arguments.get(1) : pre;
        Map<String, Scalar> fields = new LinkedHashMap<>();
        map(state).forEach((key, field) -> fields.put((String) key, (Scalar) field));
        leaves.add(new Outcome(path, accepted, reason, fields));
    }

    String invariant(Map<String, Scalar> state) {
        List<String> conditions = new ArrayList<>();
        for (Object function : list(document.get("invariants"))) {
            conditions.add(bool(invoke(map(function), List.of(state))));
        }
        return smt.and(conditions.toArray(new String[0]));
    }

    private Object invoke(Map<?, ?> fn, List<?> args) {
        List<?> params = list(fn.get("params"));
        if (params.size() != args.size()) throw unsupported("function arity");
        Map<String, Object> env = new HashMap<>();
        for (int i = 0; i < args.size(); i++) env.put(name(map(params.get(i))), args.get(i));
        return eval(fn.get("body"), env);
    }

    private Object eval(Object expression, Map<String, Object> env) {
        Map<?, ?> node = map(expression);
        String op = (String) node.get("op");
        switch (op) {
            case "var": return Objects.requireNonNull(env.get(name(node)), "unbound " + name(node));
            case "bool": return new Scalar("Bool", node.get("value").toString());
            case "nat": case "int": return new Scalar("Int", Smt.integer(node.get("value")));
            case "symbol": return (String) node.get("value");
            case "construct": return new Variant(name(node), arguments(node, env));
            case "call": return call(name(node), arguments(node, env));
            case "let": {
                Map<String, Object> inner = new HashMap<>(env);
                inner.put(name(node), eval(node.get("value"), env));
                return eval(node.get("body"), inner);
            }
            case "record": case "with": {
                Map<Object, Object> fields = new LinkedHashMap<>();
                if (op.equals("with")) fields.putAll(map(eval(node.get("base"), env)));
                map(node.get("fields")).forEach((field, value) -> fields.put(field, eval(value, env)));
                return fields;
            }
            case "field": return Objects.requireNonNull(map(eval(node.get("base"), env)).get(name(node)));
            case "if": {
                String condition = bool(eval(node.get("condition"), env));
                return choice(condition, eval(node.get("then"), env), eval(node.get("else"), env));
            }
            case "match": {
                Object subject = eval(node.get("value"), env);
                for (Object arm : list(node.get("arms"))) {
                    Map<String, Object> inner = new HashMap<>(env);
                    if (matches(map(map(arm).get("pattern")), subject, inner)) return eval(map(arm).get("body"), inner);
                }
                throw unsupported("unmatched variant " + subject);
            }
            case "not": return new Scalar("Bool", smt.not(bool(eval(node.get("value"), env))));
            case "eq": case "neq": case "and": case "or": case "implies": {
                Object left = eval(node.get("lhs"), env), right = eval(node.get("rhs"), env);
                if (op.equals("eq") || op.equals("neq")) {
                    String eq = equality(left, right);
                    return new Scalar("Bool", op.equals("eq") ? eq : smt.not(eq));
                }
                return new Scalar("Bool", smt.term("Bool", op.equals("implies") ? "=>" : op, bool(left), bool(right)));
            }
            default: throw unsupported(op);
        }
    }

    private Object choice(String condition, Object a, Object b) {
        if (a instanceof Scalar && b instanceof Scalar) {
            Scalar yes = (Scalar) a, no = (Scalar) b;
            if (!yes.sort.equals(no.sort)) throw unsupported("conditional sort");
            return new Scalar(yes.sort, smt.term(yes.sort, "ite", condition, yes.term, no.term));
        }
        if (a instanceof Map && b instanceof Map) {
            Map<Object, Object> result = new LinkedHashMap<>();
            map(a).forEach((field, v) -> result.put(field, choice(condition, v, map(b).get(field))));
            return result;
        }
        return new Choice(condition, a, b);
    }

    private String equality(Object a, Object b) {
        if (a instanceof Scalar && b instanceof Scalar) {
            return smt.term("Bool", "=", ((Scalar) a).term, ((Scalar) b).term);
        }
        if (a instanceof String && b instanceof String) return Boolean.toString(a.equals(b));
        throw unsupported("structural equality");
    }

    private boolean matches(Map<?, ?> pattern, Object value, Map<String, Object> env) {
        switch ((String) pattern.get("op")) {
            case "wildcard": return true;
            case "bind": env.put(name(pattern), value); return true;
            case "construct":
                if (!(value instanceof Variant)) throw unsupported("symbolic scalar pattern");
                Variant variant = (Variant) value;
                if (!name(pattern).equals(variant.name)) return false;
                List<?> pats = list(pattern.get("args"));
                for (int i = 0; i < pats.size(); i++) {
                    if (!matches(map(pats.get(i)), variant.arguments.get(i), env)) return false;
                }
                return true;
            default: throw unsupported("pattern " + pattern);
        }
    }

    private Object call(String function, List<Object> args) {
        Map<?, ?> functions = map(document.get("functions"));
        if (functions.containsKey(function)) return invoke(map(functions.get(function)), args);
        if (function.equals("$reject_with_successor")) return new Variant("StepResult.rejected", args);
        if (function.startsWith("Bool.")) {
            String op = function.substring(5);
            if (op.equals("not")) return new Scalar("Bool", smt.not(bool(args.get(0))));
            if (op.equals("and") || op.equals("or")) {
                return new Scalar("Bool", smt.term("Bool", op, bool(args.get(0)), bool(args.get(1))));
            }
        }
        if ((function.startsWith("Nat.") || function.startsWith("Int.")) && args.size() == 2) {
            String op = function.substring(4);
            String lhs = ((Scalar) args.get(0)).term, rhs = ((Scalar) args.get(1)).term;
            switch (op) {
                case "+": case "-": case "*":
                    String result = smt.term("Int", op, lhs, rhs);
                    if (function.equals("Nat.-")) {
                        result = smt.term("Int", "ite", smt.term("Bool", "<", lhs, rhs), "0", result);
                    }
                    return new Scalar("Int", result);
                case "<": case "<=": case ">": case ">=": case "==": case "!=":
                    String cmp = op.equals("==") ? "=" : op.equals("!=") ? "distinct" : op;
                    return new Scalar("Bool", smt.term("Bool", cmp, lhs, rhs));
                default: break;
            }
        }
        throw unsupported(function);
    }

    private List<Object> arguments(Map<?, ?> node, Map<String, Object> env) {
        List<Object> args = new ArrayList<>();
        for (Object expr : list(node.get("args"))) args.add(eval(expr, env));
        return args;
    }

    private static IllegalArgumentException unsupported(String what) {
        return new IllegalArgumentException("unsupported model expression: " + what);
    }

    private static String bool(Object value) {
        Scalar scalar = (Scalar) value;
        if (!"Bool".equals(scalar.sort)) throw unsupported("non-boolean condition");
        return scalar.term;
    }
    private static String name(Map<?, ?> node) { return (String) node.get("name"); }
    private static Map<?, ?> map(Object value) { return (Map<?, ?>) Objects.requireNonNull(value); }
    private static List<?> list(Object value) { return (List<?>) Objects.requireNonNull(value); }
}
