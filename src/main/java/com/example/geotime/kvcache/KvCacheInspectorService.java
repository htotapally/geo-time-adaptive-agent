package com.example.geotime.kvcache;

import com.example.geotime.blackboard.memory.KvCachePromptBuilder;
import com.example.geotime.security.CurrentUserProvider;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

@Service
public class KvCacheInspectorService {

    private final KvCachePromptBuilder promptBuilder;
    private final CurrentUserProvider currentUserProvider;
    private final RestClient bifrostClient;
    private final String model;

    public KvCacheInspectorService(
            KvCachePromptBuilder promptBuilder,
            CurrentUserProvider currentUserProvider,
            @Value("${spring.ai.openai.base-url:http://docker.internal}") String bifrostBaseUrl,
            @Value("${spring.ai.openai.chat.options.model:gemini/gemini-3.5-flash-lite}") String model) {
        this.promptBuilder = promptBuilder;
        this.currentUserProvider = currentUserProvider;
        this.bifrostClient = RestClient.builder()
                .baseUrl(bifrostBaseUrl)
                .build();
        this.model = model;
    }

    public Map<String, Object> runSideBySideComparison(String userQuery) {
        String tenantId = currentUserProvider.currentUser().userId();

        // 1. CACHE HIT: Static prefix at byte 0, volatile metadata at the tail
        String hitTurn1 = promptBuilder.buildCacheHitSystemPrompt(tenantId);
        String hitTurn2 = promptBuilder.buildCacheHitSystemPrompt(tenantId);

        ProbeMetrics hitWarmup = callBifrost(hitTurn1, "Warmup turn: reply READY.");
        ProbeMetrics hitMeasured = callBifrost(hitTurn2, userQuery);

        // 2. CACHE BUST: Volatile timestamp/nonce at byte 0 invalidates prefix blocks
        String bustTurn1 = promptBuilder.buildCacheBustSystemPrompt(tenantId);
        String bustTurn2 = promptBuilder.buildCacheBustSystemPrompt(tenantId);

        ProbeMetrics bustWarmup = callBifrost(bustTurn1, "Warmup turn: reply READY.");
        ProbeMetrics bustMeasured = callBifrost(bustTurn2, userQuery);

        return Map.of(
                "model", model,
                "cacheHit", Map.of(
                        "strategy", "STATIC_FIRST_PREFIX",
                        "warmup", hitWarmup,
                        "measured", hitMeasured,
                        "prefixPreview", hitTurn2.substring(0, 130) + " ... [VOLATILE_TAIL]"
                ),
                "cacheBust", Map.of(
                        "strategy", "VOLATILE_HEAD_PREFIX",
                        "warmup", bustWarmup,
                        "measured", bustMeasured,
                        "prefixPreview", bustTurn2.substring(0, 130) + " ... [STATIC_TAIL]"
                )
        );
    }

    private ProbeMetrics callBifrost(String systemPrompt, String userMessage) {
        Map<String, Object> payload = Map.of(
                "model", model,
                "max_tokens", 140,
                "temperature", 0.0,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userMessage)
                )
        );

        long startNs = System.nanoTime();
        JsonNode response = bifrostClient.post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(JsonNode.class);
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

        JsonNode usage = response != null ? response.path("usage") : null;
        int promptTokens = usage != null ? usage.path("prompt_tokens").asInt(0) : 0;
        int completionTokens = usage != null ? usage.path("completion_tokens").asInt(0) : 0;
        int cachedTokens = usage != null
                ? usage.path("prompt_tokens_details").path("cached_tokens").asInt(0)
                : 0;

        double hitRatio = promptTokens > 0 ? (cachedTokens * 100.0) / promptTokens : 0.0;
        String answer = response != null
                ? response.path("choices").path(0).path("message").path("content").asText("")
                : "";

        return new ProbeMetrics(
                latencyMs,
                promptTokens,
                cachedTokens,
                completionTokens,
                Math.round(hitRatio * 10.0) / 10.0,
                answer
        );
    }

    public record ProbeMetrics(
            long totalLatencyMs,
            int promptTokens,
            int cachedTokens,
            int completionTokens,
            double cacheHitPercent,
            String sampleOutput
    ) {}
}
