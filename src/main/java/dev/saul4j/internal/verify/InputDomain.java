package dev.saul4j.internal.verify;

import java.math.BigInteger;
import java.util.Map;

/** Intersection of a Saul input type with the values of its Java primitive representation. */
public final class InputDomain {
    private final Class<?> javaType;
    private final BigInteger minimum;
    private final BigInteger maximum;
    private final boolean fullModelDomain;

    private InputDomain(Class<?> javaType, BigInteger minimum, BigInteger maximum, boolean fullModelDomain) {
        this.javaType = javaType;
        this.minimum = minimum;
        this.maximum = maximum;
        this.fullModelDomain = fullModelDomain;
    }

    static InputDomain of(Class<?> javaType, Map<?, ?> scalar) {
        Object name = scalar.get("name");
        if (!"scalar".equals(scalar.get("kind"))) throw incompatible(javaType, name);
        if ("Bool".equals(name) && javaType == boolean.class) return new InputDomain(javaType, null, null, true);
        if (!"Nat".equals(name) && !"Int".equals(name)) throw incompatible(javaType, name);
        BigInteger low = javaMinimum(javaType);
        BigInteger high = javaMaximum(javaType);
        BigInteger modelLow = "Nat".equals(name) ? BigInteger.ZERO : null;
        BigInteger modelHigh = null;
        if (scalar.get("bounds") instanceof Map<?, ?>) {
            Map<?, ?> bounds = (Map<?, ?>) scalar.get("bounds");
            modelLow = exactInteger(bounds.get("lower"));
            modelHigh = exactInteger(bounds.get("upper"));
        }
        BigInteger min = modelLow == null ? low : low.max(modelLow);
        BigInteger max = modelHigh == null ? high : high.min(modelHigh);
        if (min.compareTo(max) > 0) throw new IllegalArgumentException("Java and Saul input domains do not intersect");
        return new InputDomain(javaType, min, max, min.equals(modelLow) && max.equals(modelHigh));
    }

    static InputDomain primitive(Class<?> javaType) {
        if (javaType == boolean.class) return new InputDomain(javaType, null, null, true);
        return new InputDomain(javaType, javaMinimum(javaType), javaMaximum(javaType), true);
    }

    private static IllegalArgumentException incompatible(Class<?> javaType, Object name) {
        return new IllegalArgumentException("unsupported representation " + javaType.getTypeName() + " for Saul " + name);
    }

    public Class<?> javaType() { return javaType; }
    public boolean booleanDomain() { return javaType == boolean.class; }
    public BigInteger minimum() { return minimum; }
    public BigInteger maximum() { return maximum; }
    public boolean fullModelDomain() { return fullModelDomain; }

    public boolean contains(Object value) {
        if (booleanDomain()) return value instanceof Boolean;
        try {
            BigInteger integer = exactInteger(value);
            return integer.compareTo(minimum) >= 0 && integer.compareTo(maximum) <= 0;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public Object toJava(Object value) {
        Object model = toModel(value);
        if (booleanDomain()) return model;
        BigInteger integer = (BigInteger) model;
        if (javaType == byte.class) return integer.byteValueExact();
        if (javaType == short.class) return integer.shortValueExact();
        if (javaType == char.class) return (char) integer.intValueExact();
        if (javaType == int.class) return integer.intValueExact();
        return integer.longValueExact();
    }

    public Object toModel(Object value) {
        if (!contains(value)) throw new IllegalArgumentException("input " + value + " is outside " + this);
        return booleanDomain() ? value : exactInteger(value);
    }

    static BigInteger exactInteger(Object value) {
        if (value instanceof BigInteger) return (BigInteger) value;
        if (value instanceof Character) return BigInteger.valueOf((Character) value);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigInteger.valueOf(((Number) value).longValue());
        }
        throw new IllegalArgumentException("expected exact integer, got " + value);
    }

    static boolean supports(Class<?> type) {
        return type == boolean.class || type == byte.class || type == short.class || type == char.class
                || type == int.class || type == long.class;
    }

    private static BigInteger javaMinimum(Class<?> type) {
        if (type == char.class) return BigInteger.ZERO;
        return BigInteger.ONE.shiftLeft(signedBits(type) - 1).negate();
    }

    private static BigInteger javaMaximum(Class<?> type) {
        if (type == char.class) return BigInteger.valueOf(Character.MAX_VALUE);
        return BigInteger.ONE.shiftLeft(signedBits(type) - 1).subtract(BigInteger.ONE);
    }

    private static int signedBits(Class<?> type) {
        if (type == byte.class) return Byte.SIZE;
        if (type == short.class) return Short.SIZE;
        if (type == int.class) return Integer.SIZE;
        if (type == long.class) return Long.SIZE;
        throw incompatible(type, "integer");
    }

    @Override public String toString() {
        return booleanDomain() ? "Bool" : javaType.getTypeName() + " [" + minimum + ", " + maximum + "]";
    }
}
