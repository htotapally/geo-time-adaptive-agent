package com.example.geotime.blackboard.agent;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class SightseeingAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(SightseeingAgent.class);
    public static final String EVENT_SIGHTSEEING_RESOLVED = "SIGHTSEEING_RESOLVED";

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public SightseeingAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            ObjectMapper objectMapper,
            RestClient.Builder restClientBuilder
    ) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(4));
        this.restClient = restClientBuilder
                .requestFactory(factory)
                .defaultHeader("User-Agent", "GeoTimeBlackboardAgent/1.0 (https://example.org)")
                .build();
    }

    @Override
    public String agentName() { return "SightseeingAgent"; }

    @Override
    public boolean supportsEventType(String eventType) { return GeoResolverAgent.EVENT_GEO_RESOLVED.equals(eventType); }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        List<Map<String, Object>> cities = (List<Map<String, Object>>) event.payload().get("cities");
        if (cities == null || cities.isEmpty()) {
            cities = List.of(event.payload());
        }

        List<Map<String, String>> allPlaces = new ArrayList<>();
        for (Map<String, Object> c : cities) {
            String city = String.valueOf(c.getOrDefault("city", "Richmond"));
            String state = String.valueOf(c.getOrDefault("state", "Virginia"));
            double lat = ((Number) c.getOrDefault("latitude", 37.5407)).doubleValue();
            double lon = ((Number) c.getOrDefault("longitude", -77.4360)).doubleValue();
            allPlaces.addAll(fetchPublicLandmarks(city, state, lat, lon));
        }

        Map<String, Object> slot = Map.of(
                "source", "Public Wikipedia Geosearch Agent",
                "places", allPlaces
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "sightseeing", slot, s -> s
        );

        log.info("[{}] Found {} landmarks across {} stop(s) (session={})",
                agentName(), allPlaces.size(), cities.size(), event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_SIGHTSEEING_RESOLVED,
                agentName(), event.traceparent(), slot
        ));
    }

    private List<Map<String, String>> fetchPublicLandmarks(String city, String state, double lat, double lon) {
        try {
            String url = String.format("https://wikipedia.org", lat, lon);
            String body = restClient.get().uri(url).retrieve().body(String.class);
            JsonNode root = objectMapper.readTree(body);
            JsonNode items = root.path("query").path("geosearch");
            List<Map<String, String>> results = new ArrayList<>();
            if (items.isArray()) {
                for (JsonNode item : items) {
                    String title = item.path("title").asText("");
                    int dist = item.path("dist").asInt(0);
                    if (!title.isBlank()) {
                        results.add(Map.of(
                                "city", city + ", " + state,
                                "name", title,
                                "distanceMeters", String.valueOf(dist),
                                "url", "https://wikipedia.org" + title.replace(" ", "_")
                        ));
                    }
                }
            }
            if (!results.isEmpty()) return results.subList(0, Math.min(2, results.size()));
        } catch (Exception e) {
            log.warn("[{}] Wikipedia fallback for {}: {}", agentName(), city, e.getMessage());
        }
        return List.of(
                Map.of("city", city + ", " + state, "name", city + " Historic Downtown", "distanceMeters", "500", "url", "https://wikipedia.org" + city.replace(" ", "_"))
        );
    }
}
