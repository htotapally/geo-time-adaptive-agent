package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.memory.KvCachePromptBuilder;
import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.memory.LongTermMemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Component
public class SynthesizerAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(SynthesizerAgent.class);
    public static final String EVENT_BLACKBOARD_RESOLVED = "BLACKBOARD_RESOLVED";

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final KvCachePromptBuilder promptBuilder;
    private final LongTermMemoryStore mem0MemoryService;;
    private final ChatClient chatClient;

    public SynthesizerAgent(BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(stateStore, streamBus, new KvCachePromptBuilder(), null, null);
    }

    @Autowired
    public SynthesizerAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            KvCachePromptBuilder promptBuilder,
            @Autowired(required = false) LongTermMemoryStore mem0MemoryService,
            @Autowired(required = false) ChatClient.Builder chatClientBuilder
    ) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.promptBuilder = promptBuilder;
        this.mem0MemoryService = mem0MemoryService;
        this.chatClient = (chatClientBuilder != null) ? chatClientBuilder.build() : null;
    }

    @Override
    public String agentName() { return "SynthesizerAgent"; }

    @Override
    public boolean supportsEventType(String eventType) {
        return TimeZoneAgent.EVENT_TIMEZONE_RESOLVED.equals(eventType)
                || SightseeingAgent.EVENT_SIGHTSEEING_RESOLVED.equals(eventType);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        BlackboardState current = stateStore.load(event.userId(), event.sessionId())
                .orElseThrow(() -> new IllegalStateException("Missing Blackboard state for session=" + event.sessionId()));

        if ("RESOLVED".equals(current.status())) return;
        if (!current.slots().containsKey("time") || !current.slots().containsKey("sightseeing")) return;

        Map<String, Object> geo = (Map<String, Object>) current.slots().getOrDefault("geo", Map.of());
        Map<String, Object> time = (Map<String, Object>) current.slots().getOrDefault("time", Map.of());
        Map<String, Object> sight = (Map<String, Object>) current.slots().getOrDefault("sightseeing", Map.of());

        String city = String.valueOf(geo.getOrDefault("city", "Unknown City"));
        String state = String.valueOf(geo.getOrDefault("state", ""));
        String zone = String.valueOf(time.getOrDefault("timeZone", "UTC"));
        String localTime = String.valueOf(time.getOrDefault("localTime", ""));
        List<Map<String, String>> stops = (List<Map<String, String>>) time.getOrDefault("stops", List.of());
        List<Map<String, String>> places = (List<Map<String, String>>) sight.getOrDefault("places", List.of());

        // 1. READ PATH: Retrieve Alice's deduplicated long-term preferences & trip facts from Mem0
        List<String> mem0Memories = fetchMem0Memories(event.userId(), current.query());

        String answer = synthesizeWithLlm(current, mem0Memories, stops, places, city, state, zone, localTime);

        Map<String, Object> synthesisSlot = Map.of(
                "answer", answer,
                "city", city,
                "state", state,
                "timeZone", zone,
                "localTime", localTime,
                "stops", stops,
                "places", places,
                "mem0MemoriesUsed", mem0Memories
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "synthesis", synthesisSlot,
                s -> {
                    java.util.Map<String, Object> nextSlots = new java.util.LinkedHashMap<>(s.slots());
                    java.util.List<java.util.Map<String, String>> hist = new java.util.ArrayList<>();
                    if (nextSlots.get("chatHistory") instanceof java.util.List<?> raw) {
                        for (Object item : raw) {
                            if (item instanceof java.util.Map<?, ?> m) {
                                hist.add(java.util.Map.of("role", String.valueOf(m.get("role")), "text", String.valueOf(m.get("text"))));
                            }
                        }
                    }
                    hist.add(java.util.Map.of("role", "assistant", "text", answer));
                    nextSlots.put("chatHistory", hist);
                    return new BlackboardState(s.sessionId(), s.userId(), s.version(), "RESOLVED",
                            s.query(), nextSlots, s.contributors(), s.updatedAt());
                }
        );

        log.info("[{}] Synthesized multi-agent reply for session={} ({} stops, {} mem0 memories)",
                agentName(), event.sessionId(), stops.size(), mem0Memories.size());

        // 2. WRITE PATH: Asynchronously extract facts & resolve itinerary updates in Mem0
        persistTurnToMem0Async(event.userId(), current.query(), answer);

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_BLACKBOARD_RESOLVED,
                agentName(), event.traceparent(), synthesisSlot
        ));
    }

    private List<String> fetchMem0Memories(String userId, String query) {
        if (mem0MemoryService == null || userId == null || userId.isBlank()) {
            return List.of();
        }
        try {
            return mem0MemoryService.searchMemories(userId, query, 5);
        } catch (Exception e) {
            log.warn("[{}] Mem0 search fallback for user={}: {}", agentName(), userId, e.getMessage());
            return List.of();
        }
    }

    private void persistTurnToMem0Async(String userId, String userQuery, String assistantReply) {
        if (mem0MemoryService == null || userId == null || userId.isBlank()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                mem0MemoryService.addConversationTurn(userId, userQuery, assistantReply);
                log.debug("[{}] Persisted turn to Mem0 for user={}", agentName(), userId);
            } catch (Exception e) {
                log.warn("[{}] Async Mem0 write failed for user={}: {}", agentName(), userId, e.getMessage());
            }
        });
    }

    private String synthesizeWithLlm(
            BlackboardState current,
            List<String> mem0Memories,
            List<Map<String, String>> stops,
            List<Map<String, String>> places,
            String city, String state, String zone, String localTime
    ) {
        if (chatClient != null) {
            String systemPrompt = promptBuilder.staticPrefix()
                    + "\nWrite a helpful, concise natural-language travel & local-time response grounded strictly in the resolved Blackboard slots and user memories below.";
            String kvPrompt = promptBuilder.buildPrompt(current, mem0Memories);

            // Retry once if Bifrost/Gemini returns an empty content block
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    var chatResponse = chatClient.prompt()
                            .system(systemPrompt)
                            .user(kvPrompt)
                            .call()
                            .chatResponse();
                    String reply = (chatResponse != null
                            && chatResponse.getResult() != null
                            && chatResponse.getResult().getOutput() != null)
                            ? chatResponse.getResult().getOutput().getText()
                            : null;
                    if (reply != null && !reply.isBlank()) {
                        return reply.trim();
                    }
                    log.warn("[{}] Empty LLM content on attempt {} for session={}", agentName(), attempt, current.sessionId());
                } catch (Exception e) {
                    log.warn("[{}] LLM synthesis attempt {} failed: {}", agentName(), attempt, e.getMessage());
                }
            }
        }
        String stopsSummary = stops.isEmpty()
                ? String.format("%s, %s (%s): %s", city, state, zone, localTime)
                : stops.stream().map(s -> s.get("city") + ", " + s.get("state") + " (" + s.get("localTime") + ")").collect(Collectors.joining(" -> "));
        String landmarksSummary = places.stream().limit(6).map(p -> p.getOrDefault("name", "")).collect(Collectors.joining(", "));
        return String.format("Route & Local Times: %s. Top sightseeing highlights: %s.", stopsSummary, landmarksSummary);
    }
}
