package io.agentrepeater.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentrepeater.protocol.model.AgentCassette;
import io.agentrepeater.protocol.redaction.PiiRedactor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serializer and deserializer for {@code .acassette.json} artifacts with built-in PII redaction.
 */
public final class CassetteCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final PiiRedactor DEFAULT_REDACTOR = new PiiRedactor();

    private CassetteCodec() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static String toRedactedJson(AgentCassette cassette) {
        try {
            JsonNode tree = MAPPER.valueToTree(cassette);
            JsonNode scrubbed = DEFAULT_REDACTOR.redactTree(tree);
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(scrubbed);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize redacted cassette", e);
        }
    }

    public static AgentCassette redactInMemory(AgentCassette cassette) {
        return fromJson(toRedactedJson(cassette));
    }

    public static void writeRedacted(AgentCassette cassette, Path targetFile) {
        try {
            Path parent = targetFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(targetFile, toRedactedJson(cassette), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write cassette file: " + targetFile, e);
        }
    }

    public static AgentCassette fromJson(String json) {
        try {
            return MAPPER.readValue(json, AgentCassette.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to parse .acassette.json payload", e);
        }
    }

    public static AgentCassette read(Path file) {
        try {
            return fromJson(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read cassette file: " + file, e);
        }
    }

    public static AgentCassette readResource(String classpathResource, ClassLoader classLoader) {
        String normalized = classpathResource.startsWith("/") ? classpathResource.substring(1) : classpathResource;
        ClassLoader cl = classLoader != null ? classLoader : Thread.currentThread().getContextClassLoader();
        try (InputStream in = cl.getResourceAsStream(normalized)) {
            if (in == null) {
                throw new IllegalArgumentException("Cassette resource not found on classpath: " + classpathResource);
            }
            return MAPPER.readValue(in, AgentCassette.class);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load cassette resource: " + classpathResource, e);
        }
    }
}
