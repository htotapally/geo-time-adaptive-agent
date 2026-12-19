package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.memory.EpisodicMemoryPromoter;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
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

    private static final String ROUTE_EXTRACTION_SYSTEM_PROMPT = """
            You are a geographic routing and entity-extraction specialist.
            Given a user's travel or time query (and optional prior city/state context), return ONLY a valid JSON array of U.S. cities to check.
            Rules:
            - If the user asks for a single city, return [{"city":"<City>","state":"<Full State Name>"}].
            - If the user asks for cities along a road trip or route between an origin and destination (e.g., "from Herndon, VA to Seattle, WA by car"), include the origin, 3 realistic major highway cities along the route, and the destination (5 stops max).
            - If the user says "in the same state" or refers to the prior city/state, inherit the state from the prior context.
            - Output strictly raw JSON array with no markdown fences or explanation.
            """;

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final EpisodicMemoryPromoter episodicMemoryPromoter;
    private final ObjectMapper objectMapper;
    private final ChatClient chatClient;

    public GeoResolverAgent(GeoTimeTools geoTimeTools, BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(geoTimeTools, stateStore, streamBus, null, new ObjectMapper(), null);
    }

    @Autowired
    public GeoResolverAgent(
            GeoTimeTools geoTimeTools,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            EpisodicMemoryPromoter episodicMemoryPromoter,
            ObjectMapper objectMapper,
            @Autowired(required = false) ChatClient.Builder chatClientBuilder
    ) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.episodicMemoryPromoter = episodicMemoryPromoter;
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
        Map<String, Object> priorGeo = stateOpt
                .map(s -> (Map<String, Object>) s.slots().getOrDefault("priorGeo", s.slots().get("geo")))
                .orElse(null);

        List<Map<String, String>> plannedStops = extractCitiesWithLlm(rawQuery, priorGeo);
        List<Map<String, Object>> resolvedCities = new ArrayList<>();

        for (Map<String, String> stop : plannedStops) {
            String city = stop.getOrDefault("city", "").trim();
            String stateHint = stop.getOrDefault("state", "").trim();
            if (city.isBlank()) continue;

            List<LocationMatch> matches = geoTimeTools.lookupLocation(city);
            if (!matches.isEmpty()) {
                LocationMatch m = matches.stream()
                        .filter(x -> !stateHint.isBlank() && x.state().equalsIgnoreCase(stateHint))
                        .findFirst()
                        .orElse(matches.getFirst());
                resolvedCities.add(Map.of(
                        "city", m.city(),
                        "county", m.county(),
                        "state", m.state(),
                        "latitude", m.latitude(),
                        "longitude", m.longitude()
                ));
            }
        }

        if (resolvedCities.isEmpty()) {
            resolvedCities.add(Map.of(
                    "city", "Richmond", "county", "City of Richmond",
                    "state", "Virginia", "latitude", 37.55376, "longitude", -77.46026
            ));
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

        log.info("[{}] LLM+Tools resolved {} stop(s): {} (session={})",
                agentName(), resolvedCities.size(),
                resolvedCities.stream().map(c -> c.get("city") + ", " + c.get("state")).toList(),
                event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_GEO_RESOLVED,
                agentName(), event.traceparent(), geoSlot
        ));
    }

    private List<Map<String, String>> extractCitiesWithLlm(String query, Map<String, Object> priorGeo) {
        if (chatClient != null) {
            try {
                String context = (priorGeo != null)
                        ? "Prior active city/state: " + priorGeo.get("city") + ", " + priorGeo.get("state") + "\n"
                        : "";
                String raw = chatClient.prompt()
                        .system(ROUTE_EXTRACTION_SYSTEM_PROMPT)
                        .user(context + "User query: " + query)
                        .call()
                        .content();
                String cleaned = raw == null ? "" : raw.replaceAll("```json|```", "").trim();
                int start = cleaned.indexOf('[');
                int end = cleaned.lastIndexOf(']');
                if (start >= 0 && end > start) {
                    JsonNode arr = objectMapper.readTree(cleaned.substring(start, end + 1));
                    List<Map<String, String>> out = new ArrayList<>();
                    for (JsonNode n : arr) {
                        String c = n.path("city").asText("").trim();
                        String s = n.path("state").asText("").trim();
                        if (!c.isBlank()) out.add(Map.of("city", c, "state", s));
                    }
                    if (!out.isEmpty()) return out;
                }
            } catch (Exception e) {
                log.warn("[{}] LLM route extraction fallback: {}", agentName(), e.getMessage());
            }
        }
        String fallbackCity = query.replace("?", "").trim();
        int inIdx = fallbackCity.toLowerCase().lastIndexOf(" in ");
        if (inIdx >= 0) fallbackCity = fallbackCity.substring(inIdx + 4).trim();
        int comma = fallbackCity.indexOf(',');
        if (comma > 0) fallbackCity = fallbackCity.substring(0, comma).trim();
        return List.of(Map.of("city", fallbackCity, "state", priorGeo != null ? String.valueOf(priorGeo.getOrDefault("state", "")) : ""));
    }
}
