package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.memory.KvCachePromptBuilder;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class SynthesizerAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(SynthesizerAgent.class);
    public static final String EVENT_BLACKBOARD_RESOLVED = "BLACKBOARD_RESOLVED";

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final KvCachePromptBuilder promptBuilder;
    private final ChatClient chatClient;

    public SynthesizerAgent(BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(stateStore, streamBus, new KvCachePromptBuilder(), null);
    }

    @Autowired
    public SynthesizerAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            KvCachePromptBuilder promptBuilder,
            @Autowired(required = false) ChatClient.Builder chatClientBuilder
    ) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.promptBuilder = promptBuilder;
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

        String answer = synthesizeWithLlm(current, stops, places, city, state, zone, localTime);

        Map<String, Object> synthesisSlot = Map.of(
                "answer", answer,
                "city", city,
                "state", state,
                "timeZone", zone,
                "localTime", localTime,
                "stops", stops,
                "places", places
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

        log.info("[{}] Synthesized multi-agent reply for session={} ({} stops)", agentName(), event.sessionId(), stops.size());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_BLACKBOARD_RESOLVED,
                agentName(), event.traceparent(), synthesisSlot
        ));
    }

    private String synthesizeWithLlm(
            BlackboardState current,
            List<Map<String, String>> stops,
            List<Map<String, String>> places,
            String city, String state, String zone, String localTime
    ) {
        if (chatClient != null) {
            try {
                String kvPrompt = promptBuilder.buildPrompt(current, List.of());
                String reply = chatClient.prompt()
                        .system(promptBuilder.staticPrefix() + "\nWrite a helpful, concise natural-language travel & local-time response grounded strictly in the resolved Blackboard slots below.")
                        .user(kvPrompt)
                        .call()
                        .content();
                if (reply != null && !reply.isBlank()) return reply.trim();
            } catch (Exception e) {
                log.warn("[{}] LLM synthesis fallback: {}", agentName(), e.getMessage());
            }
        }
        String stopsSummary = stops.isEmpty()
                ? String.format("%s, %s (%s): %s", city, state, zone, localTime)
                : stops.stream().map(s -> s.get("city") + ", " + s.get("state") + " (" + s.get("localTime") + ")").collect(Collectors.joining(" -> "));
        String landmarksSummary = places.stream().limit(6).map(p -> p.getOrDefault("name", "")).collect(Collectors.joining(", "));
        return String.format("Route & Local Times: %s. Top sightseeing highlights: %s.", stopsSummary, landmarksSummary);
    }
}
