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
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scrubs PII and credentials from cassette ASTs before persistence so production failure cassettes
 * can be safely committed to test suites or shared with CI / MCP coding agents.
 *
 * <p>Redaction is best-effort based on normalized field names and checksum-validated patterns;
 * it does not replace manual review before publishing sensitive production traces.
 */
public final class PiiRedactor {

    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "apikey",
            "xapikey",
            "authorization",
            "password",
            "passwd",
            "secret",
            "clientsecret",
            "secretkey",
            "accesskey",
            "privatekey",
            "token",
            "accesstoken",
            "refreshtoken",
            "idtoken",
            "authtoken",
            "sessiontoken",
            "cookie",
            "creditcard",
            "bankcard",
            "bankcardnumber",
            "cardnumber",
            "cvv",
            "ssn",
            "idcard",
            "identitycard",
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
    private static final Pattern CN_ID_CARD_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9])[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx](?![A-Za-z0-9])"
    );
    private static final Pattern BANK_CARD_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9])(?:62(?:[ -]?\\d){14,17}|4(?:[ -]?\\d){15}|5[1-5](?:[ -]?\\d){14}|3[47](?:[ -]?\\d){13})(?![A-Za-z0-9])"
    );
    private static final Pattern CN_MOBILE_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9])1[3-9]\\d{9}(?![A-Za-z0-9])"
    );
    private static final int[] CN_ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] CN_ID_CHECKS = "10X98765432".toCharArray();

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
                String normalizedKey = key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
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
        scrubbed = replaceValidated(scrubbed, CN_ID_CARD_PATTERN, PiiRedactor::isValidCnIdCard, "[REDACTED_ID_CARD]");
        scrubbed = replaceValidated(scrubbed, BANK_CARD_PATTERN, PiiRedactor::isValidLuhnCard, "[REDACTED_CARD]");
        scrubbed = CN_MOBILE_PATTERN.matcher(scrubbed).replaceAll("[REDACTED_PHONE]");
        return scrubbed;
    }

    private static String replaceValidated(
            String input,
            Pattern pattern,
            Predicate<String> validator,
            String replacement
    ) {
        Matcher matcher = pattern.matcher(input);
        StringBuilder sb = null;
        while (matcher.find()) {
            String candidate = matcher.group();
            if (validator.test(candidate)) {
                if (sb == null) {
                    sb = new StringBuilder(input.length());
                }
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            }
        }
        if (sb == null) {
            return input;
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static boolean isValidCnIdCard(String id) {
        if (id.length() != 18) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            sum += (c - '0') * CN_ID_WEIGHTS[i];
        }
        char expected = CN_ID_CHECKS[sum % 11];
        return Character.toUpperCase(id.charAt(17)) == expected;
    }

    private static boolean isValidLuhnCard(String raw) {
        int sum = 0;
        int digitCount = 0;
        boolean doubleDigit = false;
        for (int i = raw.length() - 1; i >= 0; i--) {
            char c = raw.charAt(i);
            if (c == ' ' || c == '-') {
                continue;
            }
            if (c < '0' || c > '9') {
                return false;
            }
            int d = c - '0';
            if (doubleDigit) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            digitCount++;
            doubleDigit = !doubleDigit;
        }
        return digitCount >= 13 && digitCount <= 19 && sum % 10 == 0;
    }
}
