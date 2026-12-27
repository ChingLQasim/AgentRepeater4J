package io.agentrepeater.protocol.redaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Scrubs PII and credentials from cassette ASTs before persistence so production failure cassettes
 * can be safely committed to test suites or shared with CI / MCP coding agents.
 */
public final class PiiRedactor {

    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "apikey",
            "api_key",
            "authorization",
            "password",
            "passwd",
            "secret",
            "accesstoken",
            "access_token",
            "refreshtoken",
            "refresh_token",
            "creditcard",
            "card_number",
            "cvv",
            "ssn",
            "idcard",
            "phone",
            "phonenumber",
            "mobile"
    );

    private static final Pattern SECRET_TOKEN_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+[A-Za-z0-9._\\-~+/]+=*|sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,})"
    );
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"
    );
    private static final Pattern CN_MOBILE_PATTERN = Pattern.compile(
            "(?<!\\d)1[3-9]\\d{9}(?!\\d)"
    );

    public JsonNode redactTree(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                String normalizedKey = key.toLowerCase(Locale.ROOT).replace("-", "");
                if (SENSITIVE_FIELD_NAMES.contains(normalizedKey)) {
                    copy.put(key, "[REDACTED_FIELD]");
                } else {
                    copy.set(key, redactTree(entry.getValue()));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode arr = JsonNodeFactory.instance.arrayNode();
            for (JsonNode item : node) {
                arr.add(redactTree(item));
            }
            return arr;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(redactText(node.asText()));
        }
        return node;
    }

    public String redactText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String scrubbed = SECRET_TOKEN_PATTERN.matcher(text).replaceAll("[REDACTED_TOKEN]");
        scrubbed = EMAIL_PATTERN.matcher(scrubbed).replaceAll("[REDACTED_EMAIL]");
        scrubbed = CN_MOBILE_PATTERN.matcher(scrubbed).replaceAll("[REDACTED_PHONE]");
        return scrubbed;
    }
}
