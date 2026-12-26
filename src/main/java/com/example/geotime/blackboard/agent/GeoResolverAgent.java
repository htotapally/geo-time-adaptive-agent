package com.example.geotime.blackboard.agent;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.memory.LongTermMemoryStore;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class GeoResolverAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(GeoResolverAgent.class);
    public static final String EVENT_QUERY_RECEIVED = "GEO_TIME_QUERY_RECEIVED";
    public static final String EVENT_GEO_RESOLVED = "GEO_RESOLVED";

    private static final String ROUTE_PROMPT = """
            You are a U.S. geographic routing and entity-extraction assistant.
            Given the conversation history and current user message, output ONLY a JSON array of U.S. cities to look up.
            Format: [{"city":"<City Name>","state":"<Full U.S. State Name>"}]
            Rules:
            1. Single city query -> 1 object in the array. Set "state": "" (empty string) UNLESS the user explicitly named a state in the prompt or it is directly inherited from conversation/episodic history. Never guess a state for ambiguous cities like Springfield or Franklin.
            2. Road trip / "cities along the way" from Origin to Destination -> return 5 major highway stops in order from Origin to Destination (Origin, 3 intermediate major cities along the interstate route, Destination).
            3. Follow-up query like "what is the next city" or "same state" -> use the conversation history and prior stops to pick the next logical city along the route or in that state.
            4. Return ONLY the raw JSON array. No prose, no markdown backticks.
            """;

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final ObjectMapper objectMapper;
    private final LongTermMemoryStore mem0MemoryService;
    private final ChatClient chatClient;

    public GeoResolverAgent(GeoTimeTools geoTimeTools, BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(geoTimeTools, stateStore, streamBus, null, new ObjectMapper(), null);
    }

    @Autowired
    public GeoResolverAgent(
            GeoTimeTools geoTimeTools,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            @Autowired(required = false) LongTermMemoryStore mem0MemoryService,
            ObjectMapper objectMapper,
            @Autowired(required = false) ChatClient.Builder chatClientBuilder
    ) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.mem0MemoryService = mem0MemoryService;
        this.objectMapper = objectMapper;
        this.chatClient = (chatClientBuilder != null) ? chatClientBuilder.build() : null;
    }

    @Override
    public String agentName() { return "GeoResolverAgent"; }

    @Override
    public boolean supportsEventType(String eventType) { return EVENT_QUERY_RECEIVED.equals(eventType); }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        String rawQuery = String.valueOf(event.payload().getOrDefault("query", "")).trim();
        Optional<BlackboardState> stateOpt = stateStore.load(event.userId(), event.sessionId());
        if (stateOpt.isEmpty()) return;
        Map<String, Object> slots = stateOpt.map(BlackboardState::slots).orElse(Map.of());
        Map<String, Object> priorGeo = (Map<String, Object>) slots.getOrDefault("priorGeo", slots.get("geo"));
        List<Map<String, String>> chatHistory = (List<Map<String, String>>) slots.getOrDefault("chatHistory", List.of());

        List<String> mem0Hints = List.of();
        if (mem0MemoryService != null && event.userId() != null && !event.userId().isBlank()) {
            try {
                mem0Hints = mem0MemoryService.searchMemories(event.userId(), rawQuery, 2);
            } catch (Exception e) {
                log.debug("[{}] Mem0 lookup skipped: {}", agentName(), e.getMessage());
            }
        }

        List<Map<String, String>> plannedStops = extractCitiesWithLlm(rawQuery, priorGeo, chatHistory, mem0Hints);
        List<Map<String, Object>> resolvedCities = new ArrayList<>();

        String lowerQuery = rawQuery.toLowerCase();
        String priorState = priorGeo != null ? String.valueOf(priorGeo.getOrDefault("state", "")).toLowerCase() : "";
        String episodicText = String.join(" ", mem0Hints).toLowerCase();
        for (Map<String, String> stop : plannedStops) {
            String city = stop.getOrDefault("city", "").trim();
            String stateHint = stop.getOrDefault("state", "").trim();
            if (plannedStops.size() == 1 && !stateHint.isBlank()) {
                String stLower = stateHint.toLowerCase();
                boolean explicitlyNamed = lowerQuery.contains(stLower);
                boolean inMemory = (!priorState.isBlank() && priorState.equals(stLower)) || episodicText.contains(stLower);
                if (!explicitlyNamed && !inMemory) {
                    stateHint = "";
                }
            }
            if (city.isBlank()) continue;
            List<LocationMatch> matches = geoTimeTools.lookupLocation(city);
            if (!matches.isEmpty()) {
                if (plannedStops.size() == 1 && stateHint.isBlank() && matches.size() > 1) {
                    Map<String, Map<String, Object>> byState = new LinkedHashMap<>();
                    for (LocationMatch m : matches) {
                        if (m.state() != null && !m.state().isBlank() && !m.state().equalsIgnoreCase("Unknown State")) {
                            byState.putIfAbsent(m.state(), Map.of(
                                    "city", m.city(), "county", m.county(), "state", m.state(),
                                    "latitude", m.latitude(), "longitude", m.longitude()
                            ));
                        }
                    }
                    if (byState.size() > 1) {
                        List<Map<String, Object>> candidates = new ArrayList<>(byState.values());
                        Map<String, Object> disambigSlot = Map.of("city", city, "candidates", candidates);
                        stateStore.mergeSlotWithRetry(
                                event.userId(), event.sessionId(), agentName(), "disambiguation", disambigSlot,
                                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "NEEDS_DISAMBIGUATION",
                                        s.query(), s.slots(), s.contributors(), s.updatedAt())
                        );
                        log.info("[{}] Ambiguous city '{}' ({} states) -> paused at NEEDS_DISAMBIGUATION (session={})",
                                agentName(), city, candidates.size(), event.sessionId());
                        return;
                    }
                }
                final String effectiveStateHint = stateHint;
                LocationMatch m = matches.stream()
                        .filter(x -> !effectiveStateHint.isBlank() && x.state().equalsIgnoreCase(effectiveStateHint))
                        .findFirst()
                        .orElse(matches.getFirst());
                resolvedCities.add(Map.of("city", m.city(), "county", m.county(), "state", m.state(), "latitude", m.latitude(), "longitude", m.longitude()));
            }
        }

        if (resolvedCities.isEmpty()) {
            resolvedCities.add(Map.of("city", "Richmond", "county", "City of Richmond", "state", "Virginia", "latitude", 37.55376, "longitude", -77.46026));
        }

        Map<String, Object> primary = resolvedCities.getFirst();
        Map<String, Object> geoSlot = new LinkedHashMap<>(primary);
        geoSlot.put("cities", resolvedCities);
        geoSlot.put("stopCount", resolvedCities.size());

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "geo", geoSlot,
                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "GEO_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt())
        );

        log.info("[{}] Resolved {} stop(s): {} (session={})", agentName(), resolvedCities.size(),
                resolvedCities.stream().map(c -> c.get("city") + ", " + c.get("state")).toList(), event.sessionId());

        streamBus.publish(BlackboardEvent.of(event.sessionId(), event.userId(), EVENT_GEO_RESOLVED, agentName(), event.traceparent(), geoSlot));
    }

    private List<Map<String, String>> extractCitiesWithLlm(
            String query, Map<String, Object> priorGeo, List<Map<String, String>> chatHistory, List<String> mem0Hints) {
        if (chatClient != null) {
            try {
                StringBuilder prompt = new StringBuilder();
                if (!mem0Hints.isEmpty()) {
                    prompt.append("User profile & location facts:\n");
                    for (String hint : mem0Hints) prompt.append("- ").append(hint).append("\n");
                }
                if (!chatHistory.isEmpty()) {
                    int fromIdx = Math.max(0, chatHistory.size() - 2);
                    prompt.append("Recent conversation (last 2 messages):\n");
                    for (Map<String, String> t : chatHistory.subList(fromIdx, chatHistory.size())) {
                        String text = String.valueOf(t.getOrDefault("text", ""));
                        if ("assistant".equalsIgnoreCase(t.get("role")) && text.length() > 140) {
                            text = text.substring(0, 140) + "...";
                        }
                        prompt.append("- ").append(t.get("role")).append(": ").append(text).append("\n");
                    }
                }
                if (priorGeo != null && priorGeo.get("cities") instanceof List<?> rawCities) {
                    List<String> compactStops = rawCities.stream()
                            .filter(Map.class::isInstance)
                            .map(m -> ((Map<?, ?>) m).get("city") + ", " + ((Map<?, ?>) m).get("state"))
                            .toList();
                    if (!compactStops.isEmpty()) {
                        prompt.append("Prior resolved stops: ").append(compactStops).append("\n");
                    }
                }
                prompt.append("Current user query: ").append(query);

                var chatResponse = chatClient.prompt().system(ROUTE_PROMPT).user(prompt.toString()).call().chatResponse();
                String raw = (chatResponse != null && chatResponse.getResult() != null && chatResponse.getResult().getOutput() != null)
                        ? chatResponse.getResult().getOutput().getText()
                        : null;
                log.info("[{}] Raw LLM route response: {}", agentName(), raw);
                String cleaned = raw == null ? "" : raw.replaceAll("```json|```", "").trim();
                int s = cleaned.indexOf('['), e = cleaned.lastIndexOf(']');
                if (s >= 0 && e > s) {
                    JsonNode arr = objectMapper.readTree(cleaned.substring(s, e + 1));
                    List<Map<String, String>> out = new ArrayList<>();
                    for (JsonNode n : arr) {
                        String c = n.path("city").asText("").trim(), st = n.path("state").asText("").trim();
                        if (!c.isBlank()) out.add(Map.of("city", c, "state", st));
                    }
                    if (!out.isEmpty()) return out;
                }
            } catch (Exception ex) {
                log.warn("[{}] LLM route extraction fallback: {}", agentName(), ex.getMessage());
            }
        }
        return List.of(Map.of("city", "Richmond", "state", "Virginia"));
    }
}
