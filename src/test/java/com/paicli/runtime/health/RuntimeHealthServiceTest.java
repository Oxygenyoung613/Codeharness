package com.paicli.runtime.health;

import com.paicli.browser.BrowserSession;
import com.paicli.llm.LlmClient;
import com.paicli.rag.EmbeddingClient;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class RuntimeHealthServiceTest {

    @Test
    void buildsNoNetworkCapabilitySnapshotWithExpectedCoreStates() {
        RuntimeHealthService service = RuntimeHealthService.builder()
                .workflowAvailable(true)
                .sideGit(null)
                .llmClient(new StubLlmClient())
                .embeddingClient(new EmbeddingClient("ollama", "nomic-embed-text", "http://127.0.0.1:11434", "secret"))
                .browserSession(new BrowserSession())
                .clock(Clock.fixed(Instant.parse("2026-08-12T08:00:00Z"), ZoneOffset.UTC))
                .build();

        RuntimeCapabilities capabilities = service.capabilities();

        assertEquals("2026-08-12T08:00:00Z", capabilities.observedAt());
        assertEquals(RuntimeCapabilityStatus.DEGRADED, capabilities.status());
        assertEquals(RuntimeCapabilityStatus.READY, capabilities.capability("core").status());
        assertEquals(RuntimeCapabilityStatus.READY, capabilities.capability("workflow").status());
        assertEquals(RuntimeCapabilityStatus.DISABLED, capabilities.capability("side_git").status());
        assertEquals(RuntimeCapabilityStatus.READY, capabilities.capability("llm").status());
        assertEquals("deepseek", capabilities.capability("llm").details().get("provider"));
        assertEquals(RuntimeCapabilityStatus.DEGRADED, capabilities.capability("embedding").status());
        assertEquals(RuntimeCapabilityStatus.DISABLED, capabilities.capability("mcp").status());
        assertEquals(RuntimeCapabilityStatus.DISABLED, capabilities.capability("browser").status());

        RuntimeHealthReport live = service.live();
        RuntimeHealthReport ready = service.ready();
        assertEquals(RuntimeCapabilityStatus.READY, live.status());
        assertEquals(RuntimeCapabilityStatus.DEGRADED, ready.status());
        assertEquals("ready", ready.check());
    }

    @Test
    void defaultSnapshotDoesNotRunOptionalProbes() {
        AtomicInteger probeCalls = new AtomicInteger();
        RuntimeHealthService service = RuntimeHealthService.builder()
                .optionalProbe("embedding", () -> {
                    probeCalls.incrementAndGet();
                    return RuntimeCapability.ready("embedding", "Endpoint is reachable");
                })
                .build();

        RuntimeCapabilities ordinary = service.capabilities();

        assertEquals(0, probeCalls.get());
        assertEquals(RuntimeCapabilityStatus.DISABLED, ordinary.capability("embedding").status());

        RuntimeCapabilities probed = service.capabilitiesWithOptionalProbes();

        assertEquals(1, probeCalls.get());
        assertEquals(RuntimeCapabilityStatus.READY, probed.capability("embedding").status());
    }

    @Test
    void componentFailuresBecomeNoSecretDownResponses() {
        RuntimeHealthService service = RuntimeHealthService.builder()
                .coreCheck(() -> {
                    throw new IllegalStateException("Authorization: Bearer sk-should-not-leak");
                })
                .build();

        RuntimeHealthReport live = service.live();

        assertEquals(RuntimeCapabilityStatus.DOWN, live.status());
        assertEquals("Capability check failed", live.components().get("core").summary());
        assertFalse(service.liveJson().contains("sk-should-not-leak"));
    }

    @Test
    void stripsSensitiveDetailsAndSummaryValuesBeforeSerialization() {
        RuntimeCapability capability = new RuntimeCapability("llm", RuntimeCapabilityStatus.READY,
                "Authorization: Bearer sk-sensitive-value", Map.of(
                "provider", "deepseek",
                "api_key", "sk-sensitive-value",
                "nested", Map.of("token", "also-hidden", "model", "v4"),
                "safe_values", List.of("ok", "DEEPSEEK_API_KEY=hidden")
        ));

        assertEquals("Authorization: Bearer [redacted]", capability.summary());
        assertFalse(capability.details().containsKey("api_key"));
        assertEquals(Map.of("model", "v4"), capability.details().get("nested"));
        assertEquals(List.of("ok", "DEEPSEEK_API_KEY=[redacted]"), capability.details().get("safe_values"));
        assertNull(new RuntimeCapabilities(Instant.EPOCH, Map.of("LLM", capability)).capability("missing"));
        assertEquals(capability, new RuntimeCapabilities(Instant.EPOCH, Map.of("LLM", capability))
                .capability("llm"));
    }

    private static final class StubLlmClient implements LlmClient {
        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getModelName() {
            return "DeepSeek-V4-Flash";
        }

        @Override
        public String getProviderName() {
            return "DeepSeek";
        }
    }
}
