package dev.saul4j.internal.verify;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A single obligation. All solver identifiers are generated locally. */
final class Smt {
    static final String VERSION = "5.4.1";
    private final Map<String, String> definitions = new LinkedHashMap<>();
    private final List<String> variables = new ArrayList<>();
    private final StringBuilder program = new StringBuilder();
    private final List<String> assumptions = new ArrayList<>();

    static String integer(Object number) {
        BigInteger n = new BigInteger(number.toString());
        return n.signum() < 0 ? "(- " + n.negate() + ")" : n.toString();
    }

    String variable(String sort) {
        String name = "v" + variables.size();
        variables.add(name);
        program.append("(declare-const ").append(name).append(' ').append(sort).append(")\n");
        return name;
    }

    String term(String sort, String op, String... args) {
        String expression = "(" + op + " " + String.join(" ", args) + ")";
        return rawTerm(sort, expression);
    }

    String rawTerm(String sort, String expression) {
        return definitions.computeIfAbsent(sort + " " + expression, ignored -> {
            String name = "t" + definitions.size();
            program.append("(define-fun ").append(name).append(" () ").append(sort).append(' ')
                    .append(expression).append(")\n");
            return name;
        });
    }

    String and(String... terms) { return combine(true, Arrays.asList(terms)); }
    String or(List<String> terms) { return combine(false, terms); }
    private String combine(boolean conjunction, List<String> terms) {
        String identity = Boolean.toString(conjunction), absorbing = Boolean.toString(!conjunction);
        List<String> rest = new ArrayList<>();
        for (String part : terms) {
            if (absorbing.equals(part)) return absorbing;
            if (!identity.equals(part)) rest.add(part);
        }
        if (rest.isEmpty()) return identity;
        if (rest.size() == 1) return rest.get(0);
        return term("Bool", conjunction ? "and" : "or", rest.toArray(new String[0]));
    }

    String not(String value) {
        if ("true".equals(value)) return "false";
        if ("false".equals(value)) return "true";
        return term("Bool", "not", value);
    }
    void assume(String condition) { assumptions.add(condition); }

    static final class Answer {
        final boolean satisfiable;
        final Map<String, Object> values;
        Answer(boolean satisfiable, Map<String, Object> values) {
            this.satisfiable = satisfiable;
            this.values = Collections.unmodifiableMap(values);
        }
    }

    /** Assumptions alone and assumptions plus disagreement are checked separately. */
    Answer check(String solver, int timeoutMillis, String condition, boolean assignment) throws IOException {
        if (timeoutMillis <= 0) throw new IllegalArgumentException("solver timeout must be positive");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        String version = run(Arrays.asList(solver, "-version"), deadline);
        if (!version.matches("Z3 version " + Pattern.quote(VERSION) + "(?: - .*|)")) {
            throw new IOException("requires Z3 " + VERSION + ", found " + version);
        }
        StringBuilder query = new StringBuilder("(set-option :timeout ").append(timeoutMillis).append(")\n")
                .append(program);
        for (String assumption : assumptions) query.append("(assert ").append(assumption).append(")\n");
        query.append("(assert ").append(condition).append(")\n(check-sat)\n");
        Path input = Files.createTempFile("saul-obligation-", ".smt2");
        try {
            Files.writeString(input, query + "(get-info :reason-unknown)\n");
            List<String> command = Arrays.asList(solver, "-smt2", input.toString());
            String[] responseLines = run(command, deadline).split("\\R", 2);
            String status = responseLines[0];
            if ("unsat".equals(status)) return new Answer(false, Map.of());
            if ("unknown".equals(status) && responseLines.length == 2
                    && responseLines[1].matches("\\(:reason-unknown \"(?:timeout|canceled)\"\\)")) {
                throw new IOException("solver timeout");
            }
            if (!"sat".equals(status)) throw new IOException("solver returned " + status);
            if (!assignment || variables.isEmpty()) return new Answer(true, Map.of());
            query.append("(get-value (").append(String.join(" ", variables)).append("))\n");
            Files.writeString(input, query);
            String response = run(command, deadline);
            if (!response.startsWith("sat\n")) throw new IOException("solver model unavailable: " + response);
            return new Answer(true, values(response.substring(4)));
        } finally {
            Files.deleteIfExists(input);
        }
    }

    private Map<String, Object> values(String document) throws IOException {
        String value = document.trim();
        if (!value.startsWith("(") || !value.endsWith(")")) throw new IOException("invalid solver model");
        Matcher parser = Pattern.compile("\\s*\\((v[0-9]+)\\s+(true|false|[0-9]+|\\(-\\s+[0-9]+\\))\\)")
                .matcher(value.substring(1, value.length() - 1).trim());
        Map<String, Object> values = new LinkedHashMap<>();
        int offset = 0;
        while (parser.find()) {
            if (parser.start() != offset) throw new IOException("invalid solver assignment");
            offset = parser.end();
            String atom = parser.group(2);
            Object result = atom.equals("true") || atom.equals("false") ? Boolean.valueOf(atom)
                    : new BigInteger(atom.replaceAll("[()\\s]", ""));
            if (values.put(parser.group(1), result) != null) throw new IOException("duplicate solver assignment");
        }
        if (offset != value.substring(1, value.length() - 1).trim().length()
                || values.size() != variables.size() || !values.keySet().containsAll(variables)) {
            throw new IOException("incomplete solver assignment");
        }
        return values;
    }

    private static String run(List<String> command, long deadline) throws IOException {
        Path output = Files.createTempFile("saul-solver-", ".out");
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw new IOException("solver timeout");
            }
            if (Files.size(output) > 4_000_000) throw new IOException("solver response exceeds 4 MB");
            String response = Files.readString(output, StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) throw new IOException("solver failed: " + response);
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("solver interrupted", interrupted);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(output);
        }
    }
}
