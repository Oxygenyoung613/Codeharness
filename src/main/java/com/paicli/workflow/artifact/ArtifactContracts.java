package com.paicli.workflow.artifact;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class ArtifactContracts {
    public static final int SCHEMA_VERSION = 1;
    public static final String SIDE_GIT_PRODUCER = "paicli.sidegit.v1";
    public static final String COMMAND_PRODUCER = "paicli.command-runner.v1";
    public static final String JUNIT_PRODUCER = "paicli.junit-xml.v1";
    public static final String EXECUTION_RESULT_PRODUCER = "paicli.workflow-engine.v1";

    private static final Map<ArtifactKind, Set<String>> TRUSTED_PRODUCERS = Map.of(
            ArtifactKind.SIDE_GIT_DIFF, Set.of(SIDE_GIT_PRODUCER),
            ArtifactKind.COMMAND_RECEIPT, Set.of(COMMAND_PRODUCER),
            ArtifactKind.TEST_REPORT, Set.of(JUNIT_PRODUCER),
            ArtifactKind.EXECUTION_RESULT, Set.of(EXECUTION_RESULT_PRODUCER)
    );
    private static final Map<ArtifactKind, Class<?>> PAYLOAD_TYPES = Map.of(
            ArtifactKind.SIDE_GIT_DIFF, SideGitDiffArtifact.class,
            ArtifactKind.COMMAND_RECEIPT, CommandReceiptArtifact.class,
            ArtifactKind.TEST_REPORT, TestReportArtifact.class,
            ArtifactKind.EXECUTION_RESULT, ExecutionResultArtifact.class
    );

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .registerModule(timeModule())
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private ArtifactContracts() {
    }

    private static SimpleModule timeModule() {
        SimpleModule module = new SimpleModule("paicli-workflow-time");
        module.addSerializer(Instant.class, new JsonSerializer<>() {
            @Override
            public void serialize(Instant value, JsonGenerator generator, SerializerProvider serializers)
                    throws IOException {
                generator.writeString(value.toString());
            }
        });
        module.addDeserializer(Instant.class, new JsonDeserializer<>() {
            @Override
            public Instant deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                return Instant.parse(parser.getValueAsString());
            }
        });
        return module;
    }

    public static <T> ArtifactEnvelope<T> envelope(
            ArtifactKind kind, String runId, String stepId, int attempt, String producer, T payload) {
        String hash = payloadSha256(payload);
        String id = "artifact_" + UUID.randomUUID().toString().replace("-", "");
        return new ArtifactEnvelope<>(id, SCHEMA_VERSION, kind, runId, stepId, attempt,
                producer, Instant.now(), hash, payload);
    }

    public static ArtifactEnvelope<ExecutionResultArtifact> executionResultEnvelope(
            String runId, String stepId, int attempt, Object executorResult) {
        JsonNode result = CANONICAL_MAPPER.valueToTree(executorResult);
        return envelope(ArtifactKind.EXECUTION_RESULT, runId, stepId, attempt,
                EXECUTION_RESULT_PRODUCER, new ExecutionResultArtifact(result));
    }

    public static String payloadSha256(Object payload) {
        try {
            JsonNode tree = CANONICAL_MAPPER.valueToTree(payload);
            return sha256(CANONICAL_MAPPER.writeValueAsBytes(tree));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("artifact payload cannot be serialized", e);
        }
    }

    public static boolean isValid(ArtifactEnvelope<?> envelope, String runId, String stepId, int attempt) {
        if (envelope == null || envelope.schemaVersion() != SCHEMA_VERSION || envelope.payload() == null) {
            return false;
        }
        if (!runId.equals(envelope.runId()) || !stepId.equals(envelope.stepId()) || attempt != envelope.attempt()) {
            return false;
        }
        if (!TRUSTED_PRODUCERS.getOrDefault(envelope.kind(), Set.of()).contains(envelope.producer())) {
            return false;
        }
        if (!PAYLOAD_TYPES.getOrDefault(envelope.kind(), Void.class).isInstance(envelope.payload())) {
            return false;
        }
        return constantTimeEquals(payloadSha256(envelope.payload()), envelope.payloadSha256());
    }

    public static ObjectMapper mapper() {
        return CANONICAL_MAPPER.copy();
    }

    public static String canonicalJson(Object value) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("value cannot be serialized", e);
        }
    }

    public static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }
}
