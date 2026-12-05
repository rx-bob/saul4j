package dev.saul4j.internal.verify;

import dev.saul4j.SaulAction;
import dev.saul4j.SaulContract;
import dev.saul4j.SaulField;
import dev.saul4j.SaulInit;
import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulSubject;
import dev.saul4j.internal.MachineAdapter;
import dev.saul4j.internal.MachineAdapter.StepResult;
import dev.saul4j.internal.RejectionMappings;
import dev.saul4j.internal.ReplayBinding;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Resolved direct JVM binding to a verified Saul machine. */
public final class VerificationSubject implements ReplayBinding {
    private final Class<?> subjectType;
    private final Class<?> bindingType;
    private final Constructor<?> constructor;
    private final String constructorDescriptor;
    private final Map<String, Method> actions;
    private final Map<String, String> actionDescriptors;
    private final Map<String, Field> projectedFields;
    private final RejectionMappings rejections;

    private VerificationSubject(Class<?> subjectType, Class<?> bindingType, Constructor<?> constructor,
                                Map<String, Method> actions, Map<String, Field> projectedFields) {
        this.subjectType = subjectType;
        this.bindingType = bindingType;
        this.constructor = accessible(constructor);
        this.constructorDescriptor = descriptor(constructor, void.class);
        Map<String, String> descriptors = new LinkedHashMap<>();
        actions.forEach((name, method) -> {
            accessible(method);
            descriptors.put(name, descriptor(method, method.getReturnType()));
        });
        projectedFields.values().forEach(VerificationSubject::accessible);
        this.actions = Map.copyOf(actions);
        this.actionDescriptors = Map.copyOf(descriptors);
        this.projectedFields = Map.copyOf(projectedFields);
        this.rejections = new RejectionMappings(bindingType, actions.keySet());
    }

    public static VerificationSubject resolve(Class<?> subjectType, Class<?> bindingType, Map<?, ?> description) {
        if (!Modifier.isFinal(subjectType.getModifiers()) || subjectType.isEnum()
                || subjectType.isPrimitive() || subjectType.isArray()) {
            throw new IllegalArgumentException("Verification requires a final service class: " + subjectType.getName());
        }
        rejectAdapters(subjectType);
        if (bindingType != subjectType) rejectAdapters(bindingType);
        if (!Boolean.TRUE.equals(description.get("ok")) || description.containsKey("world_type")) {
            throw new IllegalArgumentException("Verification requires a described machine with no world state");
        }
        Map<Object, Map<?, ?>> types = new LinkedHashMap<>();
        for (Object value : (List<?>) description.get("types")) {
            Map<?, ?> type = (Map<?, ?>) value;
            types.put(type.get("id"), type);
        }
        List<Constructor<?>> constructors = new ArrayList<>();
        for (Constructor<?> member : subjectType.getDeclaredConstructors()) {
            if (member.isAnnotationPresent(SaulInit.class)) constructors.add(member);
        }
        Constructor<?> constructor = unique("@SaulInit constructor of " + subjectType.getName(), constructors);
        requireParameters(constructor, (List<?>) description.get("init"), types);

        Map<String, Method> actions = new LinkedHashMap<>();
        for (Object value : (List<?>) types.get(description.get("action_type")).get("constructors")) {
            Map<?, ?> action = (Map<?, ?>) value;
            String name = (String) action.get("name");
            List<Method> candidates = new ArrayList<>();
            for (Method method : subjectType.getDeclaredMethods()) {
                SaulAction annotation = method.getAnnotation(SaulAction.class);
                if (method.isSynthetic() || method.isBridge()) continue;
                if (annotation == null && (Modifier.isStatic(method.getModifiers())
                        || !Modifier.isPublic(method.getModifiers()))) continue;
                if (name.equals(annotation == null || annotation.value().isEmpty()
                        ? method.getName() : annotation.value())) candidates.add(method);
            }
            Method method = unique("action '" + name + "'", candidates);
            requireParameters(method, (List<?>) action.get("arguments"), types);
            SaulAction annotation = method.getAnnotation(SaulAction.class);
            boolean falseReturn = annotation != null && annotation.rejectOnFalse();
            if (Modifier.isStatic(method.getModifiers())
                    || (annotation != null && annotation.rejectOnEmpty())
                    || method.getReturnType() != (falseReturn ? boolean.class : void.class)) {
                throw new IllegalArgumentException("Unsupported direct action " + method);
            }
            actions.put(name, method);
        }

        Map<String, Field> fields = new LinkedHashMap<>();
        for (Object value : (List<?>) types.get(description.get("state_type")).get("fields")) {
            Map<?, ?> fieldType = (Map<?, ?>) value;
            String name = (String) fieldType.get("name");
            List<Field> candidates = new ArrayList<>();
            for (Field field : subjectType.getDeclaredFields()) {
                SaulField annotation = field.getAnnotation(SaulField.class);
                if (annotation != null ? name.equals(annotation.value())
                        : name.equals(field.getName()) || MachineAdapter.snakeToCamel(name).equals(field.getName())) {
                    candidates.add(field);
                }
            }
            Field field = unique("field '" + name + "'", candidates);
            if (Modifier.isStatic(field.getModifiers()) || !compatible(field.getType(), types.get(fieldType.get("type")))) {
                throw new IllegalArgumentException("Unsupported direct field " + field);
            }
            fields.put(name, field);
        }
        return new VerificationSubject(subjectType, bindingType, constructor, actions, fields);
    }

    private static void rejectAdapters(Class<?> type) {
        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            for (Method method : cursor.getDeclaredMethods()) {
                if (method.isAnnotationPresent(SaulSubject.class)
                        || method.isAnnotationPresent(SaulInit.class)
                        || method.isAnnotationPresent(SaulField.class)) {
                    throw new IllegalArgumentException("Verification requires a direct binding: " + method);
                }
            }
        }
    }

    private static void requireParameters(Executable member, List<?> parameters, Map<Object, Map<?, ?>> types) {
        Class<?>[] javaTypes = member.getParameterTypes();
        if (javaTypes.length != parameters.size()) {
            throw new IllegalArgumentException("Wrong number of parameters in " + member);
        }
        for (int i = 0; i < javaTypes.length; i++) {
            Object type = ((Map<?, ?>) parameters.get(i)).get("type");
            if (!compatible(javaTypes[i], types.get(type))) {
                throw new IllegalArgumentException("Unsupported parameter " + (i + 1) + " in " + member);
            }
        }
    }

    private static boolean compatible(Class<?> javaType, Map<?, ?> modelType) {
        if (!"scalar".equals(modelType.get("kind"))) return false;
        Object name = modelType.get("name");
        if ("Bool".equals(name)) return javaType == boolean.class;
        return ("Nat".equals(name) || "Int".equals(name))
                && (javaType == byte.class || javaType == short.class || javaType == int.class || javaType == long.class);
    }

    private static <T> T unique(String label, List<T> members) {
        if (members.size() != 1) {
            throw new IllegalArgumentException((members.isEmpty() ? "Missing " : "Ambiguous ") + label
                    + (members.isEmpty() ? "" : ": " + members));
        }
        return members.get(0);
    }

    private static <T extends AccessibleObject> T accessible(T member) {
        if (!member.trySetAccessible()) throw new IllegalArgumentException("Cannot access " + member);
        return member;
    }

    private static String descriptor(Executable member, Class<?> returnType) {
        return MethodType.methodType(returnType, member.getParameterTypes()).toMethodDescriptorString();
    }

    public Class<?> subjectType() { return subjectType; }
    public Class<?> bindingType() { return bindingType; }
    public Constructor<?> constructor() { return constructor; }
    public String constructorDescriptor() { return constructorDescriptor; }
    public Map<String, Method> actions() { return actions; }
    public Map<String, String> actionDescriptors() { return actionDescriptors; }
    public Map<String, Field> projectedFields() { return projectedFields; }

    @Override
    public StepResult initialize(List<?> args, SaulReplayScope scope) throws Throwable {
        Object[] converted = MachineAdapter.convertArguments(args, constructor.getParameterTypes());
        try {
            return StepResult.accepted(constructor.newInstance(converted));
        } catch (InvocationTargetException failure) {
            return rejection("", failure.getCause());
        }
    }

    @Override
    public StepResult step(Object subject, String action, List<?> args) throws Throwable {
        requireSubject(subject);
        Method method = actions.get(action);
        if (method == null) throw new IllegalArgumentException("No direct action '" + action + "'");
        Object[] converted = MachineAdapter.convertArguments(args, method.getParameterTypes());
        try {
            Object returned = method.invoke(subject, converted);
            if (Boolean.FALSE.equals(returned)) {
                return StepResult.rejected("false_return",
                        rejections.returnReason(action, SaulContract.RejectionSource.FALSE_RETURN), null);
            }
            return StepResult.accepted(subject);
        } catch (InvocationTargetException failure) {
            return rejection(action, failure.getCause());
        }
    }

    private StepResult rejection(String action, Throwable failure) throws Throwable {
        String reason = rejections.exceptionReason(action, failure);
        SaulContract contract = bindingType.getAnnotation(SaulContract.class);
        if (reason == null && (contract == null
                || Arrays.stream(contract.rejectedExceptions()).noneMatch(type -> type.isInstance(failure)))) {
            throw failure;
        }
        return StepResult.rejected(MachineAdapter.rejectionMessage(failure), reason, failure);
    }

    @Override
    public Map<String, Object> state(Object subject, Collection<String> fields) throws IllegalAccessException {
        requireSubject(subject);
        Map<String, Object> state = new LinkedHashMap<>();
        for (String name : fields) {
            Field field = projectedFields.get(name);
            if (field == null) throw new IllegalArgumentException("No direct field '" + name + "'");
            state.put(name, field.get(subject));
        }
        return state;
    }

    private void requireSubject(Object subject) {
        if (!subjectType.isInstance(subject)) throw new IllegalArgumentException("Wrong subject type for " + subjectType.getName());
    }
}
