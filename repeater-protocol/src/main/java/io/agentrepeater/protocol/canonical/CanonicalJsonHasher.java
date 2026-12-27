package io.agentrepeater.protocol.canonical;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Deterministic JSON AST canonicalizer and SHA-256 fingerprinter for Tier-1 semantic tool matching.
 *
 * <ul>
 *   <li>Lexicographically sorts object keys at every nesting level.</li>
 *   <li>Normalizes integral floating-point numbers ({@code 10.0} -> {@code 10}).</li>
 *   <li>Strips volatile metadata fields ({@code requestId}, {@code timestamp}, {@code traceId}, etc.) and null fields.</li>
 * </ul>
 */
public final class CanonicalJsonHasher {

    public static final Set<String> DEFAULT_VOLATILE_KEYS = Set.of(
            "requestId",
            "request_id",
            "traceId",
            "trace_id",
            "spanId",
            "timestamp",
            "clientTimestamp",
            "idempotencyKey",
            "nonce"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CanonicalJsonHasher() {
    }

    public static String canonicalize(Object value) {
        return canonicalize(value, DEFAULT_VOLATILE_KEYS);
    }

    public static String canonicalize(Object value, Set<String> volatileKeys) {
        if (value == null) {
            return "{}";
        }
        JsonNode root = value instanceof JsonNode jn ? jn : MAPPER.valueToTree(value);
        JsonNode normalized = normalizeNode(root, volatileKeys == null ? Set.of() : volatileKeys);
        try {
            return MAPPER.writeValueAsString(normalized);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize canonical JSON AST", e);
        }
    }

    public static String hash(Object value) {
        return hash(value, DEFAULT_VOLATILE_KEYS);
    }

    public static String hash(Object value, Set<String> volatileKeys) {
        String canonical = canonicalize(value, volatileKeys);
        return sha256Prefixed(canonical);
    }

    public static String sha256Prefixed(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static JsonNode normalizeNode(JsonNode node, Set<String> volatileKeys) {
        if (node == null || node.isNull()) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode child = entry.getValue();
                if (volatileKeys.contains(key) || child == null || child.isNull()) {
                    continue;
                }
                sorted.put(key, normalizeNode(child, volatileKeys));
            }
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            ArrayNode arr = JsonNodeFactory.instance.arrayNode();
            for (JsonNode element : node) {
                arr.add(normalizeNode(element, volatileKeys));
            }
            return arr;
        }
        if (node.isNumber()) {
            BigDecimal dec = node.decimalValue().stripTrailingZeros();
            if (dec.scale() <= 0) {
                try {
                    return JsonNodeFactory.instance.numberNode(dec.longValueExact());
                } catch (ArithmeticException ignored) {
                    return JsonNodeFactory.instance.numberNode(dec.toBigInteger());
                }
            }
            return JsonNodeFactory.instance.numberNode(dec);
        }
        return node;
    }
}
