package dev.saul4j.codegen;

import dev.saul4j.codegen.ContractGenerator.NumericMode;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.lang.model.SourceVersion;

final class MachineSchema {
    private static final Set<String> RESERVED_TYPES = Set.of("S", "State", "Observation", "InitArgs", "Builder",
            "String", "Object", "Boolean", "Throwable", "BigInteger", "Map", "List", "LinkedHashMap",
            "Objects", "Collections", "IllegalArgumentException", "SaulTransition", "SaulReplayScope", "SaulTypedMachine",
            "Selectors", "Predicate", "SaulViolation");
    private static final Set<String> RESERVED_WORLD_TYPES = Set.of("Context", "World", "SaulWorldView");
    private static final Set<String> RESERVED_EFFECT_TYPES = Set.of("Effects", "SaulWorldEffects");
    private static final Set<String> RESERVED_MEMBERS = Set.of("build", "builder", "getClass", "toString",
            "hashCode", "equals", "clone", "finalize", "wait", "notify", "notifyAll");
    private static final Set<String> RESERVED_ACTIONS = Set.of("initialize", "observe", "machineName",
            "invokeInit", "invokeAction", "snapshot", "contractDescriptor");

    final Map<String, String> targets = new LinkedHashMap<>();
    final String machine;
    final String interfaceName;
    final List<Member> init;
    final List<Member> state;
    final List<Member> world;
    final List<Variant> actions;
    final List<Effect> effects;
    final List<ValueType> values;

    private MachineSchema(String machine, String interfaceName, List<Member> init, List<Member> state,
                          List<Member> world, List<Variant> actions, List<Effect> effects, List<ValueType> values) {
        this.machine = machine;
        this.interfaceName = interfaceName;
        this.init = init;
        this.state = state;
        this.world = world;
        this.actions = actions;
        this.effects = effects;
        this.values = values;
    }

    static MachineSchema read(Object document) {
        return read(document, NumericMode.BIG_INTEGER);
    }

    static MachineSchema read(Object document, NumericMode numericMode) {
        Map<?, ?> root = object(document);
        if (!Boolean.TRUE.equals(root.get("ok"))) {
            throw new IllegalArgumentException("libsaul could not describe the verified machine: " + root.get("error"));
        }
        Map<?, ?> version = object(root.get("schema_version"));
        if (integer(version.get("major")) != 1) {
            throw new IllegalArgumentException("unsupported machine schema major version " + version.get("major"));
        }
        integer(version.get("minor"));
        String machine = text(root.get("machine"));
        String interfaceName = identifier(machine, true) + "Adapter";
        boolean hasWorld = root.containsKey("world_type");
        List<?> effectNodes = root.containsKey("effects") ? array(root.get("effects")) : List.of();
        boolean hasEffects = !effectNodes.isEmpty();
        if (hasEffects && !hasWorld) throw new IllegalArgumentException("effects require a world type");
        Resolver resolver = new Resolver(array(root.get("types")), interfaceName, hasWorld, hasEffects, numericMode);
        resolver.names.put(interfaceName, machine);
        Map<?, ?> state = resolver.node(integer(root.get("state_type")), "record");
        Map<?, ?> actions = resolver.node(integer(root.get("action_type")), "sum");

        List<Variant> actionList = new ArrayList<>();
        Map<String, String> actionNames = new LinkedHashMap<>();
        for (Object value : array(actions.get("constructors"))) {
            Map<?, ?> action = object(value);
            String wireName = text(action.get("name"));
            String javaName = identifier(wireName, false);
            if (RESERVED_ACTIONS.contains(javaName) || (hasWorld && javaName.equals("context"))) {
                throw new IllegalArgumentException("action " + wireName + " uses reserved adapter method " + javaName);
            }
            unique(actionNames, javaName, wireName);
            String argumentType = identifier(wireName, true) + "Args";
            List<Member> args = resolver.members(action.get("arguments"), Map.of());
            if (!args.isEmpty()) resolver.registerName(argumentType, "arguments of action " + wireName);
            actionList.add(new Variant(wireName, javaName, argumentType, args));
        }
        List<Member> initMembers = resolver.members(root.get("init"), Map.of());
        List<Member> fields = resolver.members(state.get("fields"), Map.of());
        List<Member> worldFields = null;
        if (hasWorld) {
            Map<?, ?> world = resolver.node(integer(root.get("world_type")), "record");
            worldFields = resolver.members(world.get("fields"), Map.of());
        }
        List<Effect> effects = new ArrayList<>();
        Map<String, String> effectNames = new LinkedHashMap<>();
        for (Object value : effectNodes) {
            Map<?, ?> effect = object(value);
            String wireName = text(effect.get("name"));
            String javaName = identifier(wireName, false);
            if (RESERVED_MEMBERS.contains(javaName)) {
                throw new IllegalArgumentException("effect " + wireName + " uses reserved Java member " + javaName);
            }
            unique(effectNames, javaName, wireName);
            effects.add(new Effect(wireName, javaName, resolver.members(effect.get("parameters"), Map.of()),
                    resolver.resolve(integer(effect.get("result_type")), Map.of())));
        }
        MachineSchema schema = new MachineSchema(machine, interfaceName, initMembers, fields, worldFields, actionList,
                List.copyOf(effects), List.copyOf(resolver.types.values()));
        if (root.containsKey("coverage_targets")) {
            for (Object target : array(root.get("coverage_targets"))) {
                String name = text(target);
                identifier(name, true);
                unique(schema.targets, name.toUpperCase(Locale.ROOT), name);
            }
            if (!schema.targets.isEmpty()) resolver.registerName("Laws", "generated law identifiers");
        }
        return schema;
    }

    private static final class Resolver {
        final String interfaceName;
        final boolean hasWorld;
        final boolean hasEffects;
        final NumericMode numericMode;
        final Map<Integer, Map<?, ?>> graph = new LinkedHashMap<>();
        final Map<String, String> names = new LinkedHashMap<>();
        final Map<List<?>, ValueType> types = new LinkedHashMap<>();
        final Set<Integer> active = new HashSet<>();

        Resolver(List<?> types, String interfaceName, boolean hasWorld, boolean hasEffects, NumericMode numericMode) {
            this.interfaceName = interfaceName;
            this.hasWorld = hasWorld;
            this.hasEffects = hasEffects;
            this.numericMode = numericMode;
            for (Object value : types) {
                Map<?, ?> node = object(value);
                int id = integer(node.get("id"));
                if (graph.putIfAbsent(id, node) != null) {
                    throw new IllegalArgumentException("duplicate type ID " + id);
                }
            }
        }

        Map<?, ?> node(int id, String expectedKind) {
            Map<?, ?> node = graph.get(id);
            if (node == null) throw new IllegalArgumentException("undefined type ID " + id);
            if (expectedKind != null && !expectedKind.equals(node.get("kind"))) {
                throw new IllegalArgumentException("type " + id + " must be a " + expectedKind);
            }
            return node;
        }

        boolean reservedType(String name) {
            return RESERVED_TYPES.contains(name)
                    || (hasWorld && RESERVED_WORLD_TYPES.contains(name))
                    || (hasEffects && RESERVED_EFFECT_TYPES.contains(name));
        }

        void registerName(String javaName, String sourceName) {
            if (reservedType(javaName)) {
                throw new IllegalArgumentException(sourceName + " uses reserved generated type " + javaName);
            }
            unique(names, javaName, sourceName);
        }

        List<Member> members(Object rawMembers, Map<Integer, List<ValueType>> locals) {
            List<Member> members = new ArrayList<>();
            Map<String, String> javaNames = new LinkedHashMap<>();
            for (Object value : array(rawMembers)) {
                Map<?, ?> member = object(value);
                String name = text(member.get("name"));
                String javaName = identifier(name, false);
                if (RESERVED_MEMBERS.contains(javaName)) {
                    throw new IllegalArgumentException("member " + name + " uses reserved Java member " + javaName);
                }
                unique(javaNames, javaName, name);
                members.add(new Member(name, javaName, resolve(integer(member.get("type")), locals)));
            }
            return List.copyOf(members);
        }

        ValueType resolve(int id, Map<Integer, List<ValueType>> locals) {
            Map<?, ?> node = node(id, null);
            switch (text(node.get("kind"))) {
                case "scalar":
                    return ValueType.scalar(text(node.get("name")), node.get("bounds"), numericMode);
                case "record":
                case "sum":
                    return declaration(id, List.of());
                case "application":
                    List<ValueType> arguments = new ArrayList<>();
                    for (Object arg : array(node.get("type_arguments"))) arguments.add(resolve(integer(arg), locals));
                    return declaration(integer(node.get("declaration")), List.copyOf(arguments));
                case "map":
                    return map(resolve(integer(node.get("key_type")), locals),
                            resolve(integer(node.get("value_type")), locals));
                case "parameter":
                    List<ValueType> parameters = locals.get(integer(node.get("declaration")));
                    int index = integer(node.get("index"));
                    if (parameters == null || index >= parameters.size()) {
                        throw new IllegalArgumentException("unbound type parameter " + id);
                    }
                    return parameters.get(index);
                default:
                    throw new IllegalArgumentException("unsupported type kind " + node.get("kind"));
            }
        }

        ValueType map(ValueType key, ValueType value) {
            if (!key.isEnum()) throw new IllegalArgumentException("map key " + key.sourceName + " must be a payload-free sum");
            List<?> signature = List.of("map", key.sourceName, value.sourceName);
            ValueType existing = types.get(signature);
            if (existing != null) return existing;
            String name = "Map" + key.nameSuffix + value.nameSuffix;
            String source = "Map(" + key.sourceName + ", " + value.sourceName + ")";
            registerName(name, source);
            ValueType type = new ValueType(source, name, name, "map");
            type.keyType = key;
            type.valueType = value;
            types.put(signature, type);
            return type;
        }

        ValueType declaration(int id, List<ValueType> arguments) {
            Map<?, ?> node = node(id, null);
            String kind = text(node.get("kind"));
            String name = text(node.get("name"));
            if ("StepResult".equals(name)) {
                throw new IllegalArgumentException("StepResult is only supported as a transition result");
            }
            if (!kind.equals("record") && !kind.equals("sum")) {
                throw new IllegalArgumentException(name + " is not a record or sum declaration");
            }
            if (array(node.get("parameters")).size() != arguments.size()) {
                throw new IllegalArgumentException("wrong number of type arguments for " + name);
            }

            List<String> argumentNames = new ArrayList<>();
            for (ValueType argument : arguments) argumentNames.add(argument.sourceName);
            List<?> key = List.of(id, argumentNames);
            ValueType existing = types.get(key);
            if (existing != null) return existing;
            if (active.contains(id)) {
                throw new IllegalArgumentException("recursive specialization of " + name + " changes its type arguments");
            }

            String sourceName = name;
            String javaName = identifier(name, true);
            if (!arguments.isEmpty()) {
                sourceName += "(" + String.join(", ", argumentNames) + ")";
                for (ValueType argument : arguments) javaName += argument.nameSuffix;
            }
            registerName(javaName, sourceName);
            ValueType type = new ValueType(sourceName, javaName, javaName, kind);
            if (kind.equals("sum") && node.containsKey("prelude")) {
                String prelude = text(node.get("prelude"));
                if ((prelude.equals("Option") && arguments.size() == 1)
                        || (prelude.equals("Result") && arguments.size() == 2)) {
                    type.prelude = prelude;
                    type.typeArguments = arguments;
                }
            }
            types.put(key, type);

            active.add(id);
            Map<Integer, List<ValueType>> locals = Map.of(id, arguments);
            if ("record".equals(kind)) {
                type.fields = members(node.get("fields"), locals);
            } else {
                List<Variant> variants = new ArrayList<>();
                Map<String, String> variantNames = new LinkedHashMap<>();
                Map<String, String> enumNames = new LinkedHashMap<>();
                for (Object value : array(node.get("constructors"))) {
                    Map<?, ?> constructor = object(value);
                    String wireName = text(constructor.get("name"));
                    String className = identifier(wireName, true);
                    String enumName = wireName.toUpperCase(Locale.ROOT);
                    List<Member> payload = members(constructor.get("arguments"), locals);
                    variants.add(new Variant(wireName, enumName, className, payload));
                }
                if (variants.isEmpty()) throw new IllegalArgumentException("empty sum " + sourceName);
                type.variants = List.copyOf(variants);
                for (Variant variant : variants) {
                    if (type.isEnum()) {
                        unique(enumNames, variant.javaName, variant.wireName);
                        unique(variantNames, variant.typeName, variant.wireName);
                    } else {
                        if (variant.typeName.equals(javaName) || variant.typeName.equals(interfaceName)
                                || reservedType(variant.typeName)) {
                            throw new IllegalArgumentException("variant " + variant.wireName + " uses reserved generated type "
                                    + variant.typeName);
                        }
                        unique(variantNames, variant.typeName, variant.wireName);
                    }
                }
            }
            active.remove(id);
            return type;
        }
    }

    static final class Member {
        final String wireName;
        final String javaName;
        final ValueType type;

        Member(String wireName, String javaName, ValueType type) {
            this.wireName = wireName;
            this.javaName = javaName;
            this.type = type;
        }
    }

    static final class Variant {
        final String wireName;
        final String javaName;
        final String typeName;
        final List<Member> members;

        Variant(String wireName, String javaName, String typeName, List<Member> members) {
            this.wireName = wireName;
            this.javaName = javaName;
            this.typeName = typeName;
            this.members = members;
        }
    }

    static final class Effect {
        final String wireName;
        final String javaName;
        final List<Member> parameters;
        final ValueType result;

        Effect(String wireName, String javaName, List<Member> parameters, ValueType result) {
            this.wireName = wireName;
            this.javaName = javaName;
            this.parameters = parameters;
            this.result = result;
        }
    }

    static final class ValueType {
        final String sourceName;
        final String javaType;
        final String nameSuffix;
        final String kind;
        String scalarName;
        String prelude;
        List<ValueType> typeArguments = List.of();
        BigInteger lower;
        BigInteger upper;
        ValueType keyType;
        ValueType valueType;
        List<Member> fields = List.of();
        List<Variant> variants = List.of();

        ValueType(String sourceName, String javaType, String nameSuffix, String kind) {
            this.sourceName = sourceName;
            this.javaType = javaType;
            this.nameSuffix = nameSuffix;
            this.kind = kind;
        }

        static ValueType scalar(String name, Object rawBounds, NumericMode numericMode) {
            String javaType;
            switch (name) {
                case "Nat":
                case "Int": javaType = "BigInteger"; break;
                case "Bool": javaType = "Boolean"; break;
                case "Symbol": javaType = "String"; break;
                default: throw new IllegalArgumentException("unsupported scalar type " + name);
            }
            BigInteger lower = null;
            BigInteger upper = null;
            if (rawBounds != null) {
                if (!name.equals("Nat") && !name.equals("Int")) {
                    throw new IllegalArgumentException("only integer types can have bounds");
                }
                Map<?, ?> bounds = object(rawBounds);
                lower = exactInteger(bounds.get("lower"));
                upper = exactInteger(bounds.get("upper"));
                if (lower.compareTo(upper) > 0 || (name.equals("Nat") && lower.signum() < 0)) {
                    throw new IllegalArgumentException("invalid " + name + " bounds");
                }
                if (numericMode == NumericMode.COMPACT) {
                    // BigInteger.bitLength excludes the sign bit, including for negative endpoints.
                    int bits = Math.max(lower.bitLength(), upper.bitLength());
                    if (bits <= 31) javaType = "int";
                    else if (bits <= 63) javaType = "long";
                }
            }
            String label = lower == null ? name : name + "(" + lower + ".." + upper + ")";
            String suffix = lower == null ? name : name + endpointSuffix(lower) + "To" + endpointSuffix(upper);
            ValueType type = new ValueType(label, javaType, suffix, "scalar");
            type.scalarName = name;
            type.lower = lower;
            type.upper = upper;
            return type;
        }

        boolean isPrimitiveInteger() {
            return javaType.equals("int") || javaType.equals("long");
        }

        private static String endpointSuffix(BigInteger value) {
            return value.signum() < 0 ? "Minus" + value.abs() : value.toString();
        }

        boolean isEnum() {
            return "sum".equals(kind) && variants.stream().allMatch(variant -> variant.members.isEmpty());
        }
    }

    static String identifier(String name, boolean upperFirst) {
        StringBuilder result = new StringBuilder();
        boolean upper = upperFirst;
        for (int i = 0; i < name.length(); ++i) {
            char character = name.charAt(i);
            if (character == '_') {
                upper = true;
            } else if (result.length() == 0) {
                result.append(upperFirst ? Character.toUpperCase(character) : Character.toLowerCase(character));
                upper = false;
            } else {
                result.append(upper ? Character.toUpperCase(character) : character);
                upper = false;
            }
        }
        String translated = result.toString();
        if (!SourceVersion.isIdentifier(translated) || SourceVersion.isKeyword(translated)
                || Set.of("var", "record", "yield", "sealed", "permits").contains(translated)) {
            throw new IllegalArgumentException("cannot use Saul name " + name + " as a Java identifier");
        }
        return translated;
    }

    static String packageName(String name) {
        for (String segment : name.split("\\.", -1)) {
            if (!SourceVersion.isIdentifier(segment) || SourceVersion.isKeyword(segment)) {
                throw new IllegalArgumentException("invalid Java package " + name);
            }
        }
        return name;
    }

    private static void unique(Map<String, String> existing, String javaName, String sourceName) {
        String previous = existing.putIfAbsent(javaName, sourceName);
        if (previous != null) {
            throw new IllegalArgumentException(previous + " and " + sourceName + " both generate " + javaName);
        }
    }

    private static Map<?, ?> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("expected a schema object");
        return (Map<?, ?>) value;
    }

    private static List<?> array(Object value) {
        if (!(value instanceof List<?>)) throw new IllegalArgumentException("expected a schema array");
        return (List<?>) value;
    }

    private static String text(Object value) {
        if (!(value instanceof String)) throw new IllegalArgumentException("expected a schema string");
        return (String) value;
    }

    private static BigInteger exactInteger(Object value) {
        if (value instanceof BigInteger) return (BigInteger) value;
        if (value instanceof Long) return BigInteger.valueOf((Long) value);
        throw new IllegalArgumentException("expected an exact schema integer");
    }

    private static int integer(Object value) {
        if (!(value instanceof Long) || (Long) value < 0 || (Long) value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("expected a nonnegative schema integer");
        }
        return ((Long) value).intValue();
    }
}
