package io.github.synapse4j.mcp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The small conversions every MCP document reader needs: a member that is an object, an array, a
 * string or a boolean, a frozen copy of parsed JSON, or a failure naming what was expected.
 *
 * <p>
 * The parsed shapes come from the codec's {@code JsonReader.captureValue()}, which builds objects
 * with string keys; the object accessor casts that shape back without copying it.
 */
final class McpValues {

    private McpValues() {
    }

    /**
     * The value as a JSON object.
     *
     * @param value the value to read; may be {@code null}
     * @param what  what the value stands for, for the failure message
     * @return the object; never {@code null}
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> object(@Nullable Object value, String what) {
        if (value instanceof Map<?, ?>) {
            return (Map<String, Object>) value;
        }
        throw new McpException(what + " is not a JSON object");
    }

    /**
     * The value as a JSON array.
     *
     * @param value the value to read; may be {@code null}
     * @param what  what the value stands for, for the failure message
     * @return the array's elements; never {@code null}
     */
    static List<?> array(@Nullable Object value, String what) {
        if (value instanceof List<?> list) {
            return list;
        }
        throw new McpException(what + " is not a JSON array");
    }

    /**
     * An optional string member.
     *
     * @param object the object to read
     * @param field  the member name
     * @param what   what the object stands for, for the failure message
     * @return the string, or {@code null} when the member is absent or null
     */
    static @Nullable String string(Map<String, Object> object, String field, String what) {
        Object value = object.get(field);
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return text;
        }
        throw new McpException(what + " has non-string " + field);
    }

    /**
     * An optional boolean member.
     *
     * @param object the object to read
     * @param field  the member name
     * @param what   what the object stands for, for the failure message
     * @return the boolean, or {@code null} when the member is absent or null
     */
    static @Nullable Boolean bool(Map<String, Object> object, String field, String what) {
        Object value = object.get(field);
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new McpException(what + " has non-boolean " + field);
    }

    /**
     * A deep, read-only copy of a parsed JSON value.
     *
     * @param value the value to freeze; may be {@code null}
     * @return an immutable copy of maps and lists, or the value itself for primitives
     */
    static @Nullable Object freezeValue(@Nullable Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new McpException("a JSON object member has a non-string name");
                }
                copy.put(key, freezeValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(freezeValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    /**
     * A deep, read-only copy of a JSON object.
     *
     * @param object the object to freeze; never {@code null}
     * @return the frozen copy; never {@code null}
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> freeze(Map<String, Object> object) {
        return (Map<String, Object>) Objects.requireNonNull(freezeValue(object), "frozen JSON object");
    }

}
