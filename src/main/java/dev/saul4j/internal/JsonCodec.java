package dev.saul4j.internal;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Small dependency-free JSON codec. Objects use sorted keys unless the contract defines a key order. */
public final class JsonCodec {
    private JsonCodec() {}

    /** Parses UTF-8 JSON into null, Boolean, String, List, sorted Map, Long, or BigInteger. */
    public static Object parse(byte[] utf8) {
        if (utf8 == null) throw new IllegalArgumentException("JSON input is null");
        Parser parser = new Parser(utf8);
        Object value = parser.value(0);
        parser.space();
        if (!parser.end()) throw parser.error("trailing content");
        return value;
    }

    public static byte[] write(Object value) {
        return writeString(value).getBytes(StandardCharsets.UTF_8);
    }

    public static String writeString(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value);
        return out.toString();
    }

    /** Marks a map whose contract defines a canonical key order. */
    public static Map<String, Object> orderedObject(Map<String, Object> fields) {
        return new OrderedObject(fields);
    }

    private static final class OrderedObject extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        OrderedObject(Map<String, Object> fields) {
            super(fields);
        }
    }

    private static void append(StringBuilder out, Object value) {
        if (value == null) { out.append("null"); return; }
        if (value instanceof Boolean) { out.append(value); return; }
        if (value instanceof String) { quote(out, (String) value); return; }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer ||
                value instanceof Long || value instanceof BigInteger) {
            out.append(value.toString()); return;
        }
        if (value instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) value;
            Map<String, Object> ordered = value instanceof OrderedObject ? new LinkedHashMap<>() : new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("JSON object key must be a string");
                ordered.put((String) entry.getKey(), entry.getValue());
            }
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : ordered.entrySet()) {
                if (!first) out.append(',');
                first = false;
                quote(out, entry.getKey()); out.append(':'); append(out, entry.getValue());
            }
            out.append('}'); return;
        }
        if (value instanceof Iterable<?>) {
            out.append('['); boolean first = true;
            for (Object element : (Iterable<?>) value) {
                if (!first) out.append(','); first = false; append(out, element);
            }
            out.append(']'); return;
        }
        if (value.getClass().isArray()) {
            if (value instanceof byte[]) throw new IllegalArgumentException("byte[] is UTF-8 input, not a JSON value");
            out.append('['); int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) { if (i != 0) out.append(','); append(out, java.lang.reflect.Array.get(value, i)); }
            out.append(']'); return;
        }
        throw new IllegalArgumentException("unsupported JSON value: " + value.getClass().getName());
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) { out.append("\\u"); String hex = Integer.toHexString(c); for (int n = hex.length(); n < 4; n++) out.append('0'); out.append(hex); }
                    else if (Character.isHighSurrogate(c)) {
                        if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) throw new IllegalArgumentException("unpaired high surrogate in JSON string");
                        out.append(c).append(text.charAt(++i));
                    } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("unpaired low surrogate in JSON string");
                    else out.append(c);
            }
        }
        out.append('"');
    }

    private static final class Parser {
        private final byte[] source;
        private int index;

        Parser(byte[] source) {
            this.source = source;
        }

        boolean end() {
            return index == source.length;
        }

        void space() {
            while (!end()) {
                int next = peek();
                if (next != ' ' && next != '\n' && next != '\r' && next != '\t') return;
                ++index;
            }
        }

        JsonException error(String message) {
            return new JsonException(message, index);
        }

        Object value(int depth) {
            if (depth > 256) throw error("JSON nesting exceeds 256 levels");
            space();
            if (end()) throw error("expected value");
            switch (peek()) {
                case '"': return string();
                case '{': return object(depth);
                case '[': return array(depth);
                case 't': literal("true"); return Boolean.TRUE;
                case 'f': literal("false"); return Boolean.FALSE;
                case 'n': literal("null"); return null;
                default:
                    if (peek() == '-' || digit(peek())) return number();
                    throw error("expected value");
            }
        }

        private Map<String, Object> object(int depth) {
            ++index;
            space();
            Map<String, Object> result = new TreeMap<>();
            if (take('}')) return result;
            while (true) {
                space();
                if (end() || peek() != '"') throw error("expected object key");
                String key = string();
                require(':');
                if (result.containsKey(key)) throw error("duplicate object key");
                result.put(key, value(depth + 1));
                space();
                if (take('}')) return result;
                require(',');
            }
        }

        private List<Object> array(int depth) {
            ++index;
            space();
            List<Object> result = new ArrayList<>();
            if (take(']')) return result;
            while (true) {
                result.add(value(depth + 1));
                space();
                if (take(']')) return result;
                require(',');
            }
        }

        private String string() {
            require('"');
            StringBuilder out = new StringBuilder();
            while (!end()) {
                int next = read();
                if (next == '"') return out.toString();
                if (next < 0x20) throw error("unescaped control character");
                if (next == '\\') {
                    escape(out);
                } else if (next < 0x80) {
                    out.append((char) next);
                } else {
                    out.appendCodePoint(utf8(next));
                }
            }
            throw error("unterminated string");
        }

        private void escape(StringBuilder out) {
            if (end()) throw error("incomplete escape");
            switch (read()) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u':
                    char first = unicodeEscape();
                    if (Character.isHighSurrogate(first)) {
                        if (!take('\\') || !take('u')) throw error("unpaired high surrogate");
                        char second = unicodeEscape();
                        if (!Character.isLowSurrogate(second)) throw error("invalid surrogate pair");
                        out.append(first).append(second);
                    } else {
                        if (Character.isLowSurrogate(first)) throw error("unpaired low surrogate");
                        out.append(first);
                    }
                    break;
                default: throw error("invalid escape");
            }
        }

        private char unicodeEscape() {
            if (source.length - index < 4) throw error("incomplete unicode escape");
            int value = 0;
            for (int count = 0; count < 4; ++count) {
                int next = read();
                int hex = digit(next) ? next - '0' : (next | 0x20) - 'a' + 10;
                if (!(digit(next) || ((next | 0x20) >= 'a' && (next | 0x20) <= 'f')))
                    throw error("invalid unicode escape");
                value = value * 16 + hex;
            }
            return (char) value;
        }

        private int utf8(int first) {
            final int extra;
            final int minimum;
            int value;
            if (first >= 0xc2 && first <= 0xdf) {
                extra = 1;
                minimum = 0x80;
                value = first & 0x1f;
            } else if (first >= 0xe0 && first <= 0xef) {
                extra = 2;
                minimum = 0x800;
                value = first & 0x0f;
            } else if (first >= 0xf0 && first <= 0xf4) {
                extra = 3;
                minimum = 0x10000;
                value = first & 0x07;
            } else {
                throw error("invalid UTF-8 start byte");
            }
            if (source.length - index < extra) throw error("truncated UTF-8");
            for (int count = 0; count < extra; ++count) {
                int next = read();
                if ((next & 0xc0) != 0x80) throw error("invalid UTF-8 continuation");
                value = (value << 6) | (next & 0x3f);
            }
            if (value < minimum || value > Character.MAX_CODE_POINT || (value >= 0xd800 && value <= 0xdfff))
                throw error("invalid UTF-8 code point");
            return value;
        }

        private Number number() {
            int start = index;
            if (take('-') && end()) throw error("incomplete number");
            if (take('0')) {
                if (!end() && digit(peek())) throw error("leading zero");
            } else {
                if (end() || peek() < '1' || peek() > '9') throw error("invalid number");
                while (!end() && digit(peek())) ++index;
            }
            if (!end() && (peek() == '.' || peek() == 'e' || peek() == 'E'))
                throw error("only integer numbers are supported");
            String integer = new String(source, start, index - start, StandardCharsets.US_ASCII);
            try {
                return Long.valueOf(integer);
            } catch (NumberFormatException large) {
                return new BigInteger(integer);
            }
        }

        private void literal(String word) {
            for (int character = 0; character < word.length(); ++character) {
                if (!take(word.charAt(character))) throw error("invalid literal");
            }
        }

        private boolean take(char expected) {
            if (end() || peek() != expected) return false;
            ++index;
            return true;
        }

        private void require(char expected) {
            space();
            if (!take(expected)) throw error("expected '" + expected + "'");
        }

        private int peek() { return Byte.toUnsignedInt(source[index]); }
        private int read() { return Byte.toUnsignedInt(source[index++]); }
        private boolean digit(int value) { return value >= '0' && value <= '9'; }
    }

    public static final class JsonException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final int offset;
        JsonException(String message, int offset) { super(message + " at byte " + offset); this.offset = offset; }
        public int getOffset() { return offset; }
    }
}
