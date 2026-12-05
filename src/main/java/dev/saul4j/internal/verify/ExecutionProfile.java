package dev.saul4j.internal.verify;

import dev.saul4j.SaulContract;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.tree.MethodNode;

/** Eligibility, state and legal input domains for a direct verification binding. */
public final class ExecutionProfile {
    private static final List<String> ASSUMPTIONS = List.of(
            "Calls execute sequentially on an isolated subject using normal JVM semantics.",
            "External reflection, native mutation and other access outside the admitted call surface are excluded.",
            "The inspected class resources are the bytecode executed by the JVM, without instrumentation or redefinition.",
            "VM failures and resource exhaustion are excluded. Java arithmetic uses its ordinary fixed-width semantics.",
            "A scoped method claim assumes its stated pre-state and excludes intervening mutation and calls outside its scope.");

    private final VerificationSubject subject;
    private final Map<?, ?> description;
    private final PrimitiveBytecode bytecode;
    private final List<Field> concreteFields;
    private final List<String> classProblems;
    private final List<String> constructorProblems;
    private final Map<String, List<String>> actionProblems;
    private final Map<String, InputDomain> constructorDomains;
    private final Map<String, Map<String, InputDomain>> actionDomains;

    public static ExecutionProfile inspect(VerificationSubject subject, Map<?, ?> description) {
        return new ExecutionProfile(subject, description);
    }

    private ExecutionProfile(VerificationSubject subject, Map<?, ?> description) {
        this.subject = subject;
        this.description = description;
        bytecode = new PrimitiveBytecode(subject.subjectType());
        List<Field> fields = new ArrayList<>();
        List<String> surface = new ArrayList<>();
        for (Class<?> type = subject.subjectType(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers)) {
                    if (!Modifier.isFinal(modifiers) || !field.getType().isPrimitive()) {
                        surface.add("externally stored or mutable static field " + fieldId(field));
                    }
                    continue;
                }
                if (field.getType().isPrimitive()) fields.add(field);
                if (!InputDomain.supports(field.getType()) || Modifier.isVolatile(modifiers)) {
                    surface.add("unsupported instance field " + fieldId(field));
                } else if (!field.trySetAccessible()) {
                    surface.add("inaccessible instance field " + fieldId(field));
                }
                if (!Modifier.isFinal(modifiers) && !Modifier.isPrivate(modifiers)) {
                    surface.add("externally writable field " + fieldId(field));
                }
            }
            for (Method method : type.getDeclaredMethods()) {
                if (!Modifier.isPrivate(method.getModifiers()) && !subject.actions().containsValue(method)
                        && externallyMutating(method)) {
                    surface.add("unbound externally callable method " + method.toGenericString());
                }
            }
        }
        for (Constructor<?> constructor : subject.subjectType().getDeclaredConstructors()) {
            if (!Modifier.isPrivate(constructor.getModifiers()) && !subject.constructor().equals(constructor)) {
                surface.add("unbound constructor " + constructor.toGenericString());
            }
        }
        fields.sort(Comparator.comparing(ExecutionProfile::fieldId));
        concreteFields = List.copyOf(fields);
        surface.sort(String::compareTo);

        Map<Object, Map<?, ?>> types = new LinkedHashMap<>();
        for (Object type : (List<?>) description.get("types")) {
            Map<?, ?> node = (Map<?, ?>) type;
            types.put(node.get("id"), node);
        }
        List<String> shared = new ArrayList<>();
        Object choice = description.get("has_choice");
        if (!(choice instanceof Boolean)) {
            shared.add("verified machine does not describe whether it contains choices");
        } else if (Boolean.TRUE.equals(choice)) {
            shared.add("nondeterministic Saul choices are outside the execution profile");
        }

        if (description.containsKey("world_type") || description.get("effects") instanceof List<?>
                && !((List<?>) description.get("effects")).isEmpty()) {
            shared.add("world and effects are outside the execution profile");
        }
        Map<?, ?> state = types.get(description.get("state_type"));
        for (Object raw : (List<?>) state.get("fields")) {
            Map<?, ?> field = (Map<?, ?>) raw;
            Field projected = subject.projectedFields().get(field.get("name"));
            try {
                InputDomain.of(projected.getType(), types.get(field.get("type")));
            } catch (IllegalArgumentException ex) {
                shared.add("projection " + field.get("name") + ": " + ex.getMessage());
            }
        }
        List<String> init = operationProblems(subject, subject.constructor(), "", shared);
        constructorDomains = domains(subject.constructor(), (List<?>) description.get("init"), types, init);
        constructorProblems = List.copyOf(init);
        Map<String, Map<String, InputDomain>> domains = new LinkedHashMap<>();
        Map<String, List<String>> problems = new LinkedHashMap<>();
        Map<?, ?> actionType = types.get(description.get("action_type"));
        for (Object raw : (List<?>) actionType.get("constructors")) {
            Map<?, ?> action = (Map<?, ?>) raw;
            String name = (String) action.get("name");
            Method method = subject.actions().get(name);
            List<String> diagnostics = operationProblems(subject, method, name, shared);
            domains.put(name, domains(method, (List<?>) action.get("arguments"), types, diagnostics));
            problems.put(name, List.copyOf(diagnostics));
        }
        actionDomains = Collections.unmodifiableMap(domains);
        actionProblems = Collections.unmodifiableMap(problems);
        surface.addAll(constructorProblems);
        actionProblems.values().forEach(surface::addAll);
        classProblems = List.copyOf(surface);
    }

    private boolean externallyMutating(Method method) {
        PrimitiveBytecode.Result result = bytecode.inspect(method, Set.of());
        return result.writesSubject || !result.problems.isEmpty();
    }

    private List<String> operationProblems(VerificationSubject subject, Executable operation, String name,
                                           List<String> shared) {
        List<String> problems = new ArrayList<>(shared);
        Set<Class<? extends Throwable>> rejections = new HashSet<>();
        SaulContract contract = subject.bindingType().getAnnotation(SaulContract.class);
        if (contract != null) {
            Collections.addAll(rejections, contract.rejectedExceptions());
            for (SaulContract.Rejection rejection : contract.rejections()) {
                if (name.equals(rejection.action()) && rejection.source() == SaulContract.RejectionSource.EXCEPTION) {
                    rejections.add(rejection.exception());
                }
            }
        }
        problems.addAll(bytecode.inspect(operation, rejections).problems);
        return problems;
    }

    private static Map<String, InputDomain> domains(Executable operation, List<?> members,
                                                     Map<Object, Map<?, ?>> types, List<String> problems) {
        Map<String, InputDomain> domains = new LinkedHashMap<>();
        for (int i = 0; i < members.size(); i++) {
            Map<?, ?> member = (Map<?, ?>) members.get(i);
            String name = (String) member.get("name");
            try {
                domains.put(name, InputDomain.of(operation.getParameterTypes()[i], types.get(member.get("type"))));
            } catch (IllegalArgumentException ex) {
                problems.add(operation.toGenericString() + " parameter " + name + ": " + ex.getMessage());
            }
        }
        return Collections.unmodifiableMap(domains);
    }

    public boolean appliesTo(VerificationSubject subject, Map<?, ?> description) {
        return this.subject == subject && this.description == description;
    }
    public List<Field> concreteFields() { return concreteFields; }
    public boolean classEligible() { return classProblems.isEmpty(); }
    public List<String> classProblems() { return classProblems; }
    public List<String> constructorProblems() { return constructorProblems; }
    public List<String> actionProblems(String action) { return actionProblems.get(action); }
    public List<String> assumptions() { return ASSUMPTIONS; }
    public Map<String, InputDomain> constructorDomains() { return constructorDomains; }
    public Map<String, InputDomain> actionDomains(String action) { return actionDomains.get(action); }

    Set<Class<?>> inspectedClasses() { return bytecode.inspectedClasses(); }

    MethodNode method(Executable operation) { return bytecode.method(operation); }

    static String fieldId(Field field) { return field.getDeclaringClass().getName() + "." + field.getName(); }
}
