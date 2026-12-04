package dev.saul4j.internal;

import dev.saul4j.SaulAction;
import dev.saul4j.SaulContract;
import dev.saul4j.SaulContract.RejectionSource;
import dev.saul4j.SaulField;
import dev.saul4j.SaulInit;
import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulSubject;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Caches Java method handles and adapts Java objects to the libsaul machine wire model. */
public final class MachineAdapter {
    private final Class<?> subjectType;
    private final InitCall init;
    private final Map<String, List<ActionCall>> actions;
    private final Map<String, MethodHandle> fieldReaders;
    private final Class<? extends Throwable>[] rejectedTypes;
    private final RejectionMappings rejectionMappings;

    public MachineAdapter(Class<?> subjectType) {
        this(subjectType, rejectedTypes(subjectType));
    }

    /** Binds an annotated @SaulSubject factory on a JUnit fixture instance. */
    public MachineAdapter(Object fixture) {
        this(factoryBinding(fixture));
    }

    private MachineAdapter(FactoryBinding binding) {
        this(binding.subjectType, binding.init, rejectedTypes(binding.fixtureType), binding.fixtureType);
    }

    public MachineAdapter(Class<?> subjectType, Class<? extends Throwable>[] rejectedTypes) {
        this(subjectType, findInitUnchecked(subjectType), rejectedTypes, subjectType);
    }

    /** Binds a subject class using the configuration declared on its enclosing fixture. */
    public MachineAdapter(Class<?> subjectType, Class<?> bindingType, Class<? extends Throwable>[] rejectedTypes) {
        this(subjectType, findInitUnchecked(subjectType), rejectedTypes, bindingType);
    }

    private MachineAdapter(Class<?> subjectType, InitCall init, Class<? extends Throwable>[] rejectedTypes, Class<?> bindingType) {
        if (subjectType == null) throw new IllegalArgumentException("subjectType is null");
        this.subjectType = subjectType;
        this.rejectedTypes = rejectedTypes == null ? emptyTypes() : rejectedTypes.clone();
        try {
            this.init = init;
            this.actions = findActions(subjectType);
            this.rejectionMappings = new RejectionMappings(bindingType, actions.keySet());
            this.fieldReaders = new ConcurrentHashMap<String, MethodHandle>();
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("cannot bind subject " + subjectType.getName(), e);
        }
    }

    /** Invokes @SaulInit factory/constructor or the public no-arg constructor. */
    public StepResult initialize(List<?> initArgs) throws Throwable {
        return initialize(initArgs, null);
    }

    StepResult initialize(List<?> initArgs, SaulReplayScope scope) throws Throwable {
        List<?> args = initArgs == null ? Collections.emptyList() : initArgs;
        Object[] converted = init.arguments(args, scope);
        final Object value;
        try {
            value = init.handle.invokeWithArguments(converted);
        } catch (Throwable failure) {
            return exceptionRejection("", failure);
        }
        if (subjectType.isInstance(value)) return StepResult.accepted(value);
        if (Boolean.FALSE.equals(value)) {
            String reason = rejectionMappings.returnReason("", RejectionSource.FALSE_RETURN);
            if (reason != null) return StepResult.rejected("false_return", reason, null);
        }
        if (value instanceof Optional<?>) {
            Optional<?> optional = (Optional<?>) value;
            if (optional.isEmpty()) {
                String reason = rejectionMappings.returnReason("", RejectionSource.EMPTY_RETURN);
                if (reason != null) return StepResult.rejected("empty_return", reason, null);
            } else if (subjectType.isInstance(optional.get())) {
                return StepResult.accepted(optional.get());
            }
        }
        throw new IllegalStateException("init must return an instance of " + subjectType.getName());
    }

    /** Invokes action against subject. Void mutators retain subject; value methods replace it. */
    public StepResult step(Object subject, String actionName, List<?> actionArgs) throws Throwable {
        if (subject == null || !subjectType.isInstance(subject)) throw new IllegalArgumentException("subject has wrong type");
        List<ActionCall> candidates = actions.get(actionName);
        if (candidates == null) throw new IllegalArgumentException("no Java action bound for '" + actionName + "'");
        List<?> args = actionArgs == null ? Collections.emptyList() : actionArgs;
        ActionCall selected = null; Object[] converted = null;
        for (ActionCall candidate : candidates) {
            if (candidate.parameterTypes.length != args.size()) continue;
            try { converted = convertArguments(args, candidate.parameterTypes); selected = candidate; break; }
            catch (IllegalArgumentException | ArithmeticException ignored) { /* try another overload */ }
        }
        if (selected == null) throw new IllegalArgumentException("no compatible overload for action '" + actionName + "' with " + args.size() + " argument(s)");
        List<Object> callArgs = new ArrayList<Object>(converted.length + 1);
        callArgs.add(subject); Collections.addAll(callArgs, converted);
        final Object returned;
        try { returned = selected.handle.invokeWithArguments(callArgs); }
        catch (Throwable failure) {
            return exceptionRejection(actionName, failure);
        }
        if (selected.rejectOnFalse && returned instanceof Boolean) {
            return Boolean.TRUE.equals(returned) ? StepResult.accepted(subject)
                    : StepResult.rejected("false_return", rejectionMappings.returnReason(actionName, RejectionSource.FALSE_RETURN), null);
        }
        if (selected.rejectOnEmpty && returned instanceof Optional<?> && !((Optional<?>) returned).isPresent()) {
            return StepResult.rejected("empty_return", rejectionMappings.returnReason(actionName, RejectionSource.EMPTY_RETURN), null);
        }
        Object next = returned == null ? subject : returned;
        if (returned instanceof Optional<?>) {
            Optional<?> optional = (Optional<?>) returned;
            next = optional.isPresent() ? optional.get() : subject;
        }
        if (next == null || !subjectType.isInstance(next)) throw new IllegalStateException("action '" + actionName + "' returned incompatible state");
        return StepResult.accepted(next);
    }

    /** Extracts requested .saul fields into a deterministic state object. */
    public Map<String, Object> state(Object subject, Collection<String> fieldNames) throws Throwable {
        if (subject == null || !subjectType.isInstance(subject)) throw new IllegalArgumentException("subject has wrong type");
        Map<String, Object> state = new LinkedHashMap<String, Object>();
        for (String name : fieldNames) state.put(name, reader(name).invoke(subject));
        return state;
    }

    /** Encodes the host result for the portable replay session. */
    byte[] observation(StepResult result, Object previous, Collection<String> fieldNames) throws Throwable {
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("status", result.getStatus());
        Object subject = result.isAccepted() ? result.getState() : previous;
        if (subject != null) observation.put("state", state(subject, fieldNames));
        if (result.portableReason != null) observation.put("reason", result.portableReason);
        return JsonCodec.write(observation);
    }

    private StepResult exceptionRejection(String action, Throwable failure) throws Throwable {
        String portableReason = rejectionMappings.exceptionReason(action, failure);
        if (portableReason == null && !isRejected(failure)) throw failure;
        return StepResult.rejected(reason(failure), portableReason, failure);
    }

    private MethodHandle reader(String stateName) {
        MethodHandle cached = fieldReaders.get(stateName);
        if (cached != null) return cached;
        try {
            MethodHandle found = findReader(subjectType, stateName);
            MethodHandle prior = fieldReaders.putIfAbsent(stateName, found);
            return prior == null ? found : prior;
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("no readable Java member for state field '" + stateName + "' on " + subjectType.getName(), e);
        }
    }

    private static MethodHandle findReader(Class<?> type, String stateName) throws ReflectiveOperationException {
        List<Method> methods = allMethods(type);
        // Explicit mapping wins, then bean getters, then direct/record-style accessors.
        for (Method method : methods) {
            SaulField annotation = method.getAnnotation(SaulField.class);
            if (annotation != null && annotation.value().equals(stateName) && method.getParameterTypes().length == 0) return unreflect(type, method);
        }
        String camel = snakeToCamel(stateName);
        String cap = capitalize(camel);
        String[] names = {"get" + cap, "is" + cap, camel, stateName};
        for (String name : names) for (Method method : methods) {
            if (method.getName().equals(name) && method.getParameterTypes().length == 0 && method.getReturnType() != Void.TYPE)
                return unreflect(type, method);
        }
        for (Class<?> c = type; c != null; c = c.getSuperclass()) for (Field field : c.getDeclaredFields()) {
            SaulField annotation = field.getAnnotation(SaulField.class);
            if (field.getName().equals(camel) || field.getName().equals(stateName) || (annotation != null && annotation.value().equals(stateName)))
                return lookup(type, field.getDeclaringClass()).unreflectGetter(field);
        }
        throw new NoSuchFieldException(stateName);
    }

    private static MethodHandle unreflect(Class<?> lookupType, Method method) throws IllegalAccessException {
        return lookup(lookupType, method.getDeclaringClass()).unreflect(method);
    }

    private static MethodHandles.Lookup lookup(Class<?> lookupType, Class<?> declaring) throws IllegalAccessException {
        try { return MethodHandles.privateLookupIn(declaring, MethodHandles.lookup()); }
        catch (IllegalAccessException inaccessible) { return MethodHandles.publicLookup(); }
    }

    private static InitCall findInit(Class<?> type) throws ReflectiveOperationException {
        List<InitCall> found = new ArrayList<InitCall>();
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        for (Constructor<?> constructor : type.getDeclaredConstructors()) if (constructor.isAnnotationPresent(SaulInit.class)) {
            MethodHandle handle = lookup(type, type).unreflectConstructor(constructor);
            found.add(new InitCall(handle, constructor.getParameterTypes()));
        }
        for (Method method : allMethods(type)) if (method.isAnnotationPresent(SaulInit.class)) {
            if (!Modifier.isStatic(method.getModifiers())) throw new IllegalArgumentException("@SaulInit method must be static");
            found.add(new InitCall(unreflect(type, method), method.getParameterTypes()));
        }
        if (found.size() > 1) throw new IllegalArgumentException("subject has multiple @SaulInit members");
        if (found.size() == 1) return found.get(0);
        Constructor<?> noArgs = type.getConstructor();
        return new InitCall(lookup(type, type).unreflectConstructor(noArgs), noArgs.getParameterTypes());
    }

    private static InitCall findInitUnchecked(Class<?> type) {
        try { return findInit(type); }
        catch (ReflectiveOperationException e) { throw new IllegalArgumentException("cannot bind init for " + type.getName(), e); }
    }

    private static FactoryBinding factoryBinding(Object fixture) {
        if (fixture == null) throw new IllegalArgumentException("fixture is null");
        List<Method> factories = new ArrayList<Method>();
        for (Method method : allMethods(fixture.getClass())) if (method.isAnnotationPresent(SaulSubject.class)) factories.add(method);
        if (factories.size() != 1) throw new IllegalArgumentException("fixture must have exactly one @SaulSubject factory method");
        Method factory = factories.get(0);
        Class<?> declaredType = factory.getAnnotation(SaulSubject.class).subjectType();
        Class<?> subjectType = declaredType == Void.class ? factory.getReturnType() : declaredType;
        if (factory.getReturnType() == Void.TYPE || subjectType.isPrimitive()) {
            throw new IllegalArgumentException("@SaulSubject factory must declare a subject type");
        }
        try {
            MethodHandle handle = unreflect(fixture.getClass(), factory);
            if (!Modifier.isStatic(factory.getModifiers())) handle = handle.bindTo(fixture);
            return new FactoryBinding(subjectType, new InitCall(handle, factory.getParameterTypes()), fixture.getClass());
        } catch (IllegalAccessException e) { throw new IllegalArgumentException("cannot access @SaulSubject factory", e); }
    }

    private static Map<String, List<ActionCall>> findActions(Class<?> type) throws ReflectiveOperationException {
        Map<String, List<ActionCall>> found = new HashMap<String, List<ActionCall>>();
        for (Method method : allMethods(type)) {
            SaulAction annotation = method.getAnnotation(SaulAction.class);
            if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() == Void.TYPE || method.getReturnType() == type || annotation != null) {
                if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.isSynthetic()) continue;
                if (!Modifier.isPublic(method.getModifiers()) && annotation == null) continue;
                String name = annotation != null && !annotation.value().isEmpty() ? annotation.value() : method.getName();
                ActionCall call = new ActionCall(unreflect(type, method), method.getParameterTypes(),
                        annotation != null && annotation.rejectOnFalse(), annotation != null && annotation.rejectOnEmpty());
                List<ActionCall> overloads = found.get(name);
                if (overloads == null) { overloads = new ArrayList<ActionCall>(); found.put(name, overloads); }
                overloads.add(call);
            }
        }
        for (List<ActionCall> calls : found.values()) Collections.sort(calls, (a, b) -> Integer.compare(a.parameterTypes.length, b.parameterTypes.length));
        return found;
    }

    private boolean isRejected(Throwable failure) {
        for (Class<? extends Throwable> rejected : rejectedTypes) if (rejected != null && rejected.isInstance(failure)) return true;
        return false;
    }
    private static String reason(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty() ? failure.getClass().getSimpleName() : message;
    }

    private static Object[] convertArguments(List<?> args, Class<?>[] targetTypes) {
        if (args.size() != targetTypes.length) throw new IllegalArgumentException("expected " + targetTypes.length + " argument(s), got " + args.size());
        Object[] converted = new Object[targetTypes.length];
        for (int i = 0; i < converted.length; i++) converted[i] = convert(args.get(i), targetTypes[i]);
        return converted;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convert(Object value, Class<?> target) {
        if (value == null) { if (target.isPrimitive()) throw new IllegalArgumentException("null for primitive " + target.getName()); return null; }
        Class<?> boxed = box(target);
        if (boxed.isInstance(value)) return value;
        if (Number.class.isAssignableFrom(boxed) && value instanceof Number) {
            BigInteger n = value instanceof BigInteger ? (BigInteger) value : BigInteger.valueOf(((Number) value).longValue());
            if (boxed == BigInteger.class) return n;
            if (boxed == Long.class) return Long.valueOf(n.longValueExact());
            if (boxed == Integer.class) return Integer.valueOf(n.intValueExact());
            if (boxed == Short.class) return Short.valueOf(n.shortValueExact());
            if (boxed == Byte.class) return Byte.valueOf(n.byteValueExact());
            if (boxed == Double.class) return Double.valueOf(n.doubleValue());
            if (boxed == Float.class) return Float.valueOf(n.floatValue());
        }
        if (boxed == String.class && value instanceof Map<?, ?> && ((Map<?, ?>) value).get("$sym") instanceof String)
            return ((Map<?, ?>) value).get("$sym");
        if (boxed == Boolean.class && value instanceof Boolean) return value;
        if (target.isEnum() && value instanceof String) return Enum.valueOf((Class<? extends Enum>) target, (String) value);
        if (target.isEnum() && value instanceof Map<?, ?> && ((Map<?, ?>) value).get("$sym") instanceof String)
            return Enum.valueOf((Class<? extends Enum>) target, (String) ((Map<?, ?>) value).get("$sym"));
        if (target.isAssignableFrom(value.getClass())) return value;
        if (value instanceof Map<?, ?>) return mapToPojo((Map<?, ?>) value, target);
        throw new IllegalArgumentException("cannot convert " + value.getClass().getName() + " to " + target.getName());
    }

    private static Object mapToPojo(Map<?, ?> values, Class<?> target) {
        try {
            Constructor<?> constructor = target.getDeclaredConstructor();
            Object result = lookup(target, target).unreflectConstructor(constructor).invokeWithArguments();
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("POJO key must be a string");
                String key = (String) entry.getKey();
                String camel = snakeToCamel(key);
                Method setter = null;
                for (Method method : allMethods(target)) if (method.getParameterTypes().length == 1 &&
                        method.getName().equals("set" + capitalize(camel))) { setter = method; break; }
                if (setter != null) {
                    MethodHandle handle = unreflect(target, setter);
                    handle.invokeWithArguments(result, convert(entry.getValue(), setter.getParameterTypes()[0]));
                    continue;
                }
                Field selected = null;
                for (Class<?> c = target; c != null && selected == null; c = c.getSuperclass()) for (Field field : c.getDeclaredFields()) {
                    SaulField mapped = field.getAnnotation(SaulField.class);
                    if (field.getName().equals(camel) || (mapped != null && mapped.value().equals(key))) { selected = field; break; }
                }
                if (selected == null || Modifier.isFinal(selected.getModifiers())) throw new IllegalArgumentException("no writable POJO member for '" + key + "'");
                lookup(target, selected.getDeclaringClass()).unreflectSetter(selected)
                        .invokeWithArguments(result, convert(entry.getValue(), selected.getType()));
            }
            return result;
        } catch (IllegalArgumentException e) { throw e; }
        catch (Throwable e) { throw new IllegalArgumentException("cannot construct POJO " + target.getName(), e); }
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == long.class) return Long.class; if (type == int.class) return Integer.class;
        if (type == short.class) return Short.class; if (type == byte.class) return Byte.class;
        if (type == boolean.class) return Boolean.class; if (type == char.class) return Character.class;
        if (type == double.class) return Double.class; if (type == float.class) return Float.class;
        return type;
    }

    private static List<Method> allMethods(Class<?> type) {
        Map<String, Method> methods = new LinkedHashMap<String, Method>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) for (Method method : c.getDeclaredMethods()) {
            String key = method.getName() + java.util.Arrays.toString(method.getParameterTypes());
            if (!methods.containsKey(key)) methods.put(key, method);
        }
        for (Class<?> iface : type.getInterfaces()) for (Method method : iface.getMethods()) {
            String key = method.getName() + java.util.Arrays.toString(method.getParameterTypes());
            if (!methods.containsKey(key)) methods.put(key, method);
        }
        return new ArrayList<Method>(methods.values());
    }
    private static String snakeToCamel(String name) {
        StringBuilder out = new StringBuilder(); boolean upper = false;
        for (int i = 0; i < name.length(); i++) { char c = name.charAt(i); if (c == '_') upper = true; else { out.append(upper ? Character.toUpperCase(c) : c); upper = false; } }
        return out.toString();
    }
    private static String capitalize(String value) { return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1); }

    @SuppressWarnings({"unchecked", "rawtypes"}) private static Class<? extends Throwable>[] rejectedTypes(Class<?> type) {
        SaulContract contract = type.getAnnotation(SaulContract.class);
        return contract == null ? new Class[] {IllegalArgumentException.class, IllegalStateException.class} : contract.rejectedExceptions();
    }
    @SuppressWarnings({"unchecked", "rawtypes"}) private static Class<? extends Throwable>[] emptyTypes() { return new Class[0]; }

    private static final class InitCall {
        final MethodHandle handle;
        final Class<?>[] parameterTypes;
        final boolean scoped;

        InitCall(MethodHandle handle, Class<?>[] parameterTypes) {
            this.handle = handle;
            int count = parameterTypes.length;
            scoped = count > 0 && parameterTypes[count - 1] == SaulReplayScope.class;
            this.parameterTypes = Arrays.copyOf(parameterTypes, scoped ? count - 1 : count);
        }

        Object[] arguments(List<?> args, SaulReplayScope scope) {
            Object[] converted = convertArguments(args, parameterTypes);
            if (!scoped) return converted;
            if (scope == null) throw new IllegalStateException("Scoped subject construction requires a Saul replay");
            Object[] withScope = Arrays.copyOf(converted, converted.length + 1);
            withScope[converted.length] = scope;
            return withScope;
        }
    }
    private static final class FactoryBinding {
        final Class<?> subjectType; final InitCall init; final Class<?> fixtureType;
        FactoryBinding(Class<?> subjectType, InitCall init, Class<?> fixtureType) {
            this.subjectType = subjectType; this.init = init; this.fixtureType = fixtureType;
        }
    }
    private static final class ActionCall {
        final MethodHandle handle; final Class<?>[] parameterTypes; final boolean rejectOnFalse; final boolean rejectOnEmpty;
        ActionCall(MethodHandle handle, Class<?>[] parameterTypes, boolean rejectOnFalse, boolean rejectOnEmpty) {
            this.handle = handle; this.parameterTypes = parameterTypes.clone(); this.rejectOnFalse = rejectOnFalse; this.rejectOnEmpty = rejectOnEmpty;
        }
    }

    public static final class StepResult {
        private final String status;
        private final Object state;
        private final String reason;
        private final String portableReason;
        private final Throwable cause;

        private StepResult(String status, Object state, String reason, String portableReason, Throwable cause) {
            this.status = status;
            this.state = state;
            this.reason = reason;
            this.portableReason = portableReason;
            this.cause = cause;
        }

        public static StepResult accepted(Object state) { return new StepResult("accepted", state, null, null, null); }
        public static StepResult rejected(String reason) { return rejected(reason, null, null); }
        private static StepResult rejected(String reason, String portableReason, Throwable cause) {
            return new StepResult("rejected", null, reason, portableReason, cause);
        }

        public String getStatus() { return status; }
        public boolean isAccepted() { return "accepted".equals(status); }
        public Object getState() { return state; }
        public String getReason() { return reason; }
        Throwable getCause() { return cause; }
    }
}
