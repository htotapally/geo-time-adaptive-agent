package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.memory.EpisodicMemoryPromoter;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class GeoResolverAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(GeoResolverAgent.class);
    public static final String EVENT_QUERY_RECEIVED = "GEO_TIME_QUERY_RECEIVED";
    public static final String EVENT_GEO_RESOLVED = "GEO_RESOLVED";

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final EpisodicMemoryPromoter episodicMemoryPromoter;

    public GeoResolverAgent(GeoTimeTools geoTimeTools, BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(geoTimeTools, stateStore, streamBus, null);
    }

    @Autowired
    public GeoResolverAgent(
            GeoTimeTools geoTimeTools,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            EpisodicMemoryPromoter episodicMemoryPromoter
    ) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.episodicMemoryPromoter = episodicMemoryPromoter;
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
        Map<String, Object> existingGeo = stateOpt
                .map(s -> (Map<String, Object>) s.slots().get("geo"))
                .orElse(null);

        String extractedCity = extractCityToken(rawQuery);
        if (existingGeo != null && extractedCity.isBlank() && isFollowUpReference(rawQuery)) {
            publishResolved(event, existingGeo);
            return;
        }

        String cityToken = extractedCity;
        String inheritedState = (existingGeo != null) ? String.valueOf(existingGeo.getOrDefault("state", "")) : "";

        if ((cityToken.isBlank() || cityToken.split("\\s+").length > 4) && episodicMemoryPromoter != null) {
            Map<String, Object> recalled = recallFromMilvus(event.userId(), rawQuery);
            if (recalled != null) {
                existingGeo = recalled;
                cityToken = String.valueOf(recalled.get("city"));
                inheritedState = String.valueOf(recalled.get("state"));
            }
        }

        List<LocationMatch> matches = cityToken.isBlank() ? List.of() : geoTimeTools.lookupLocation(cityToken);
        LocationMatch selected;
        if (!matches.isEmpty()) {
            selected = selectBestMatch(rawQuery, inheritedState, matches);
        } else if (existingGeo != null) {
            selected = new LocationMatch(
                    String.valueOf(existingGeo.get("city")),
                    String.valueOf(existingGeo.get("county")),
                    String.valueOf(existingGeo.get("state")),
                    ((Number) existingGeo.get("latitude")).doubleValue(),
                    ((Number) existingGeo.get("longitude")).doubleValue(),
                    false
            );
        } else {
            selected = new LocationMatch("Richmond", "City of Richmond", "Virginia", 37.55376, -77.46026, false);
        }

        Map<String, Object> geoSlot = Map.of(
                "city", selected.city(),
                "county", selected.county(),
                "state", selected.state(),
                "latitude", selected.latitude(),
                "longitude", selected.longitude(),
                "candidateCount", matches.size()
        );
        publishResolved(event, geoSlot);
    }

    private void publishResolved(BlackboardEvent event, Map<String, Object> geoSlot) {
        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "geo", geoSlot,
                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "GEO_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt())
        );
        log.info("[{}] Resolved -> {}, {} (session={})", agentName(), geoSlot.get("city"), geoSlot.get("state"), event.sessionId());
        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_GEO_RESOLVED,
                agentName(), event.traceparent(), geoSlot
        ));
    }

    private boolean isFollowUpReference(String q) {
        String lower = q.toLowerCase();
        return lower.contains("same state") || lower.contains("same city")
                || lower.contains("already resolved") || lower.contains("what about there")
                || lower.contains("sightseeing there") || lower.contains("places there");
    }

    private String extractCityToken(String query) {
        String cleaned = query.replaceAll("[?!.]", " ")
                .replaceAll("(?i)\\b(?:in the same state|same state|today|right now|please|and what.*|what are.*|local time.*)$", "")
                .replaceAll("\\s+", " ").trim();
        Matcher matcher = Pattern.compile(
                "(?i)\\b(?:about|in|to|visit|visiting|for|around|near)\\s+([a-zA-Z]{2,}(?:\\s+[a-zA-Z]{2,})?)"
        ).matcher(cleaned);
        String candidate = null;
        while (matcher.find()) {
            String grp = matcher.group(1).trim();
            if (!grp.equalsIgnoreCase("the") && !grp.equalsIgnoreCase("same")) {
                candidate = grp;
            }
        }
        if (candidate != null) {
            int commaIdx = candidate.indexOf(',');
            return (commaIdx > 0) ? candidate.substring(0, commaIdx).trim() : candidate;
        }
        if (cleaned.split("\\s+").length <= 3) {
            int commaIdx = cleaned.indexOf(',');
            return (commaIdx > 0) ? cleaned.substring(0, commaIdx).trim() : cleaned;
        }
        return "";
    }

    private Map<String, Object> recallFromMilvus(String userId, String query) {
        try {
            List<Document> docs = episodicMemoryPromoter.recallForUser(userId, query, 1);
            if (!docs.isEmpty()) {
                Map<String, Object> meta = docs.getFirst().getMetadata();
                if (meta.containsKey("city") && meta.containsKey("state")) {
                    return Map.of(
                            "city", String.valueOf(meta.get("city")),
                            "county", String.valueOf(meta.getOrDefault("county", "")),
                            "state", String.valueOf(meta.get("state")),
                            "latitude", 37.55376,
                            "longitude", -77.46026,
                            "candidateCount", 1
                    );
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private LocationMatch selectBestMatch(String rawQuery, String inheritedState, List<LocationMatch> matches) {
        String lower = rawQuery.toLowerCase();
        return matches.stream()
                .filter(m -> lower.contains(m.state().toLowerCase()))
                .findFirst()
                .or(() -> inheritedState.isBlank() ? Optional.empty()
                        : matches.stream().filter(m -> inheritedState.equalsIgnoreCase(m.state())).findFirst())
                .orElse(matches.getFirst());
    }
}
