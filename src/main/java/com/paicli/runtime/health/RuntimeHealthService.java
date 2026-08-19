package com.paicli.runtime.health;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.paicli.browser.BrowserMode;
import com.paicli.browser.BrowserSession;
import com.paicli.llm.LlmClient;
import com.paicli.mcp.McpServer;
import com.paicli.mcp.McpServerManager;
import com.paicli.mcp.McpServerStatus;
import com.paicli.rag.EmbeddingClient;
import com.paicli.snapshot.SideGitManager;
import com.paicli.workflow.runtime.WorkflowRuntimeService;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Builds no-secret health and capability snapshots for the Runtime API and
 * {@code paicli doctor --json}. It deliberately does not make network calls
 * unless the caller requests {@link #capabilitiesWithOptionalProbes()} or
 * {@link #readyWithOptionalProbes()}.
 */
public final class RuntimeHealthService {
    private static final ObjectMapper JSON = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private final RuntimeCapabilityCheck coreCheck;
    private final RuntimeCapabilityCheck workflowCheck;
    private final RuntimeCapabilityCheck sideGitCheck;
    private final LlmClient llmClient;
    private final EmbeddingClient embeddingClient;
    private final McpServerManager mcpServerManager;
    private final BrowserSession browserSession;
    private final Map<String, RuntimeCapabilityCheck> optionalProbes;
    private final Clock clock;

    public RuntimeHealthService() {
        this(builder());
    }

    public RuntimeHealthService(Builder builder) {
        Builder source = Objects.requireNonNull(builder, "builder");
        this.coreCheck = source.coreCheck;
        this.workflowCheck = source.workflowCheck;
        this.sideGitCheck = source.sideGitCheck;
        this.llmClient = source.llmClient;
        this.embeddingClient = source.embeddingClient;
        this.mcpServerManager = source.mcpServerManager;
        this.browserSession = source.browserSession;
        this.optionalProbes = Map.copyOf(source.optionalProbes);
        this.clock = source.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Returns a local, no-network snapshot suitable for GET /v1/capabilities. */
    public RuntimeCapabilities capabilities() {
        return snapshot(false);
    }

    /**
     * Returns a snapshot after running caller-supplied optional probes. This is
     * intentionally separate from {@link #capabilities()} so health endpoints
     * cannot accidentally block on Ollama, a browser, or remote MCP servers.
     */
    public RuntimeCapabilities capabilitiesWithOptionalProbes() {
        return snapshot(true);
    }

    /** Returns process/local-dependency liveness only. */
    public RuntimeHealthReport live() {
        RuntimeCapability core = evaluate("core", coreCheck,
                RuntimeCapability.ready("core", "Runtime process is available"));
        RuntimeCapabilityStatus status = core.status() == RuntimeCapabilityStatus.DOWN
                ? RuntimeCapabilityStatus.DOWN
                : core.status() == RuntimeCapabilityStatus.DEGRADED
                ? RuntimeCapabilityStatus.DEGRADED
                : RuntimeCapabilityStatus.READY;
        return new RuntimeHealthReport("live", status, now(), Map.of("core", core));
    }

    /** Returns readiness based on the no-network capability snapshot. */
    public RuntimeHealthReport ready() {
        return readyFrom(capabilities());
    }

    /** Returns readiness after explicitly requested optional probes. */
    public RuntimeHealthReport readyWithOptionalProbes() {
        return readyFrom(capabilitiesWithOptionalProbes());
    }

    public String capabilitiesJson() {
        return toJson(capabilities());
    }

    public String capabilitiesWithOptionalProbesJson() {
        return toJson(capabilitiesWithOptionalProbes());
    }

    public String liveJson() {
        return toJson(live());
    }

    public String readyJson() {
        return toJson(ready());
    }

    public String readyWithOptionalProbesJson() {
        return toJson(readyWithOptionalProbes());
    }

    private RuntimeHealthReport readyFrom(RuntimeCapabilities capabilities) {
        return new RuntimeHealthReport("ready", capabilities.status(), capabilities.observedAt(),
                capabilities.capabilities());
    }

    private RuntimeCapabilities snapshot(boolean includeOptionalProbes) {
        Map<String, RuntimeCapability> components = new LinkedHashMap<>();
        components.put("core", evaluate("core", coreCheck,
                RuntimeCapability.ready("core", "Runtime process is available")));
        components.put("workflow", evaluate("workflow", workflowCheck,
                RuntimeCapability.disabled("workflow", "Workflow runtime is not installed")));
        components.put("side_git", evaluate("side_git", sideGitCheck,
                RuntimeCapability.disabled("side_git", "Side-Git is not configured")));
        components.put("llm", llmCapability());
        components.put("embedding", embeddingCapability());
        components.put("mcp", mcpCapability());
        components.put("browser", browserCapability());

        if (includeOptionalProbes) {
            optionalProbes.forEach((name, probe) -> components.put(name, evaluate(name, probe,
                    components.getOrDefault(name, RuntimeCapability.disabled(name, "Optional probe is not configured")))));
        }
        return new RuntimeCapabilities(now(), components);
    }

    private RuntimeCapability llmCapability() {
        if (llmClient == null) {
            return new RuntimeCapability("llm", RuntimeCapabilityStatus.DEGRADED,
                    "No LLM client is configured", Map.of("configured", false));
        }
        try {
            return new RuntimeCapability("llm", RuntimeCapabilityStatus.READY,
                    "LLM client is configured", Map.of(
                    "configured", true,
                    "provider", safeIdentifier(llmClient.getProviderName()),
                    "model", safeIdentifier(llmClient.getModelName()),
                    "supports_tools", llmClient.supportsTools(),
                    "supports_image_input", llmClient.supportsImageInput(),
                    "prompt_cache_mode", safeIdentifier(llmClient.promptCacheMode())
            ));
        } catch (RuntimeException ignored) {
            return new RuntimeCapability("llm", RuntimeCapabilityStatus.DEGRADED,
                    "LLM client metadata is unavailable", Map.of("configured", true));
        }
    }

    private RuntimeCapability embeddingCapability() {
        if (embeddingClient == null) {
            return new RuntimeCapability("embedding", RuntimeCapabilityStatus.DISABLED,
                    "Embedding client is not configured", Map.of("configured", false));
        }
        try {
            return new RuntimeCapability("embedding", RuntimeCapabilityStatus.DEGRADED,
                    "Embedding client is configured; endpoint was not probed", Map.of(
                    "configured", true,
                    "provider", safeIdentifier(embeddingClient.getProvider()),
                    "model", safeIdentifier(embeddingClient.getModel()),
                    "probe_required", true
            ));
        } catch (RuntimeException ignored) {
            return new RuntimeCapability("embedding", RuntimeCapabilityStatus.DEGRADED,
                    "Embedding client metadata is unavailable", Map.of("configured", true));
        }
    }

    private RuntimeCapability mcpCapability() {
        if (mcpServerManager == null) {
            return RuntimeCapability.disabled("mcp", "MCP server manager is not configured");
        }
        try {
            Collection<McpServer> servers = mcpServerManager.servers();
            if (servers == null || servers.isEmpty()) {
                return new RuntimeCapability("mcp", RuntimeCapabilityStatus.DISABLED,
                        "No MCP servers are configured", Map.of("configured_servers", 0));
            }

            int ready = 0;
            int starting = 0;
            int down = 0;
            int disabled = 0;
            for (McpServer server : servers) {
                if (server == null || server.status() == null) {
                    down++;
                    continue;
                }
                switch (server.status()) {
                    case READY -> ready++;
                    case STARTING -> starting++;
                    case ERROR -> down++;
                    case DISABLED -> disabled++;
                }
            }
            Map<String, Object> details = Map.of(
                    "configured_servers", servers.size(),
                    "ready_servers", ready,
                    "starting_servers", starting,
                    "down_servers", down,
                    "disabled_servers", disabled
            );
            if (down > 0 && ready == 0 && starting == 0) {
                return new RuntimeCapability("mcp", RuntimeCapabilityStatus.DOWN,
                        "Configured MCP servers are unavailable", details);
            }
            if (down > 0 || starting > 0) {
                return new RuntimeCapability("mcp", RuntimeCapabilityStatus.DEGRADED,
                        "Some configured MCP servers are not ready", details);
            }
            if (ready == 0) {
                return new RuntimeCapability("mcp", RuntimeCapabilityStatus.DISABLED,
                        "All configured MCP servers are disabled", details);
            }
            return new RuntimeCapability("mcp", RuntimeCapabilityStatus.READY,
                    "Configured MCP servers are ready", details);
        } catch (RuntimeException ignored) {
            return RuntimeCapability.down("mcp", "MCP server state is unavailable");
        }
    }

    private RuntimeCapability browserCapability() {
        if (browserSession == null) {
            return RuntimeCapability.disabled("browser", "Browser session is not configured");
        }
        try {
            McpServer browserServer = mcpServerManager == null ? null : mcpServerManager.server("chrome-devtools");
            if (browserServer != null) {
                return switch (browserServer.status()) {
                    case READY -> new RuntimeCapability("browser", RuntimeCapabilityStatus.READY,
                            "Chrome DevTools MCP server is ready", Map.of("mode", browserSession.mode().name()));
                    case STARTING -> new RuntimeCapability("browser", RuntimeCapabilityStatus.DEGRADED,
                            "Chrome DevTools MCP server is starting", Map.of("mode", browserSession.mode().name()));
                    case ERROR -> RuntimeCapability.down("browser", "Chrome DevTools MCP server is unavailable");
                    case DISABLED -> browserSessionCapability();
                };
            }
            return browserSessionCapability();
        } catch (RuntimeException ignored) {
            return RuntimeCapability.degraded("browser", "Browser state is unavailable");
        }
    }

    private RuntimeCapability browserSessionCapability() {
        if (browserSession.mode() == BrowserMode.SHARED && browserSession.browserUrl() != null
                && !browserSession.browserUrl().isBlank()) {
            return new RuntimeCapability("browser", RuntimeCapabilityStatus.DEGRADED,
                    "Shared browser is configured; connection was not probed", Map.of(
                    "mode", BrowserMode.SHARED.name(),
                    "probe_required", true
            ));
        }
        return new RuntimeCapability("browser", RuntimeCapabilityStatus.DISABLED,
                "Browser connector is not configured", Map.of("mode", browserSession.mode().name()));
    }

    private RuntimeCapability evaluate(String expectedName, RuntimeCapabilityCheck check, RuntimeCapability fallback) {
        if (check == null) {
            return fallback;
        }
        try {
            RuntimeCapability result = check.check();
            if (result == null) {
                return RuntimeCapability.down(expectedName, "Capability check returned no result");
            }
            return new RuntimeCapability(expectedName, result.status(), result.summary(), result.details());
        } catch (RuntimeException ignored) {
            return RuntimeCapability.down(expectedName, "Capability check failed");
        }
    }

    private Instant now() {
        return clock.instant();
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize runtime health response", e);
        }
    }

    private static String safeIdentifier(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    public static final class Builder {
        private RuntimeCapabilityCheck coreCheck;
        private RuntimeCapabilityCheck workflowCheck;
        private RuntimeCapabilityCheck sideGitCheck;
        private LlmClient llmClient;
        private EmbeddingClient embeddingClient;
        private McpServerManager mcpServerManager;
        private BrowserSession browserSession;
        private final Map<String, RuntimeCapabilityCheck> optionalProbes = new LinkedHashMap<>();
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        public Builder coreCheck(RuntimeCapabilityCheck coreCheck) {
            this.coreCheck = coreCheck;
            return this;
        }

        public Builder workflowCheck(RuntimeCapabilityCheck workflowCheck) {
            this.workflowCheck = workflowCheck;
            return this;
        }

        public Builder workflowRuntime(WorkflowRuntimeService workflowRuntime) {
            return workflowAvailable(workflowRuntime != null);
        }

        public Builder workflowAvailable(boolean available) {
            this.workflowCheck = () -> available
                    ? RuntimeCapability.ready("workflow", "Workflow runtime is available")
                    : RuntimeCapability.disabled("workflow", "Workflow runtime is not installed");
            return this;
        }

        public Builder sideGitCheck(RuntimeCapabilityCheck sideGitCheck) {
            this.sideGitCheck = sideGitCheck;
            return this;
        }

        public Builder sideGit(SideGitManager sideGitManager) {
            this.sideGitCheck = () -> {
                if (sideGitManager == null) {
                    return RuntimeCapability.disabled("side_git", "Side-Git is not configured");
                }
                if (!sideGitManager.config().enabled()) {
                    return RuntimeCapability.disabled("side_git", "Side-Git snapshots are disabled");
                }
                try {
                    java.nio.file.Path projectRoot = sideGitManager.projectRoot().toRealPath();
                    if (!java.nio.file.Files.isDirectory(projectRoot)
                            || !java.nio.file.Files.isWritable(projectRoot)) {
                        return RuntimeCapability.down("side_git", "Side-Git project root is not writable");
                    }
                    java.nio.file.Path snapshotsRoot = sideGitManager.config().snapshotsRoot();
                    java.nio.file.Files.createDirectories(snapshotsRoot);
                    if (!java.nio.file.Files.isWritable(snapshotsRoot)) {
                        return RuntimeCapability.down("side_git", "Side-Git snapshot directory is not writable");
                    }
                    return RuntimeCapability.ready("side_git", "Side-Git snapshot manager is available");
                } catch (java.io.IOException | SecurityException error) {
                    return RuntimeCapability.down("side_git", "Side-Git local storage is unavailable");
                }
            };
            return this;
        }

        public Builder llmClient(LlmClient llmClient) {
            this.llmClient = llmClient;
            return this;
        }

        public Builder embeddingClient(EmbeddingClient embeddingClient) {
            this.embeddingClient = embeddingClient;
            return this;
        }

        public Builder mcpServerManager(McpServerManager mcpServerManager) {
            this.mcpServerManager = mcpServerManager;
            return this;
        }

        public Builder browserSession(BrowserSession browserSession) {
            this.browserSession = browserSession;
            return this;
        }

        /**
         * Registers an opt-in probe, for example an Ollama or browser CDP probe.
         * The probe is never run by {@link RuntimeHealthService#capabilities()}.
         */
        public Builder optionalProbe(String capabilityName, RuntimeCapabilityCheck probe) {
            if (capabilityName == null || capabilityName.isBlank()) {
                throw new IllegalArgumentException("Capability name must not be blank");
            }
            if (probe == null) {
                throw new IllegalArgumentException("Optional probe must not be null");
            }
            optionalProbes.put(capabilityName.trim().toLowerCase(Locale.ROOT), probe);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public RuntimeHealthService build() {
            return new RuntimeHealthService(this);
        }
    }
}
