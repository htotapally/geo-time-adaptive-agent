package com.example.geotime.blackboard.agent;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.extraction.CompositeEntityExtractor;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.example.geotime.extraction.CityStop;
import com.example.geotime.extraction.DeterministicCodeExtractor;
import com.example.geotime.extraction.GeoToolsCatalogExtractor;
import com.example.geotime.extraction.SpringAiRouteExtractor;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class GeoResolverAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(GeoResolverAgent.class);
    public static final String EVENT_QUERY_RECEIVED = "GEO_TIME_QUERY_RECEIVED";
    public static final String EVENT_GEO_RESOLVED = "GEO_RESOLVED";

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final LongTermMemoryStore mem0MemoryService;
    private final CompositeEntityExtractor<List<CityStop>> entityExtractor;

    public GeoResolverAgent(GeoTimeTools geoTimeTools, BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this(
                geoTimeTools,
                stateStore,
                streamBus,
                null,
                List.of(
                        new DeterministicCodeExtractor(),
                        new GeoToolsCatalogExtractor(geoTimeTools),
                        new SpringAiRouteExtractor(null, new ObjectMapper())
                )
        );
    }

    @Autowired
    public GeoResolverAgent(
            GeoTimeTools geoTimeTools,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            @Autowired(required = false) LongTermMemoryStore mem0MemoryService,
            List<EntityExtractor<List<CityStop>>> extractors
    ) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.mem0MemoryService = mem0MemoryService;
        List<EntityExtractor<List<CityStop>>> ordered = (extractors == null || extractors.isEmpty())
                ? List.of(new DeterministicCodeExtractor(), new GeoToolsCatalogExtractor(geoTimeTools))
                : extractors;
        this.entityExtractor = new CompositeEntityExtractor<>(
                ordered,
                CompositeEntityExtractor.Mode.CASCADE,
                0.88
        );
    }

    @Override
    public String agentName() {
        return "GeoResolverAgent";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return EVENT_QUERY_RECEIVED.equals(eventType);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        String rawQuery = String.valueOf(event.payload().getOrDefault("query", "")).trim();
        Optional<BlackboardState> stateOpt = stateStore.load(event.userId(), event.sessionId());
        if (stateOpt.isEmpty()) {
            return;
        }

        Map<String, Object> slots = stateOpt.map(BlackboardState::slots).orElse(Map.of());
        Map<String, Object> priorGeo = (Map<String, Object>) slots.getOrDefault("priorGeo", slots.get("geo"));

        List<ScoredMemory> scoredMemories = List.of();
        if (mem0MemoryService != null && event.userId() != null && !event.userId().isBlank()) {
            try {
                List<String> rawHints = mem0MemoryService.searchMemories(event.userId(), rawQuery, 2);
                scoredMemories = rawHints.stream()
                        .map(h -> new ScoredMemory(h, 0.80))
                        .toList();
            } catch (Exception e) {
                log.debug("[{}] Mem0 lookup skipped: {}", agentName(), e.getMessage());
            }
        }

        // Run calibrated-CI multi-extractor ensemble (Deterministic -> GeoTools Catalog -> Spring AI LLM)
        ExtractionResult<List<CityStop>> extraction = entityExtractor.extract(rawQuery, scoredMemories, slots);
        List<CityStop> plannedStops = (extraction.entities() == null || extraction.entities().isEmpty())
                ? List.of(new CityStop("Richmond", "Virginia"))
                : extraction.entities();

        log.info("[{}] Ensemble winner={} (confidence={}, ci=[{}, {}], ambiguous={}, policy={}) -> stops={}",
                agentName(), extraction.extractorName(), extraction.confidence(),
                extraction.ciLow(), extraction.ciHigh(), extraction.ambiguous(), extraction.policyKey(), plannedStops);
        List<Map<String, Object>> resolvedCities = new ArrayList<>();
        String lowerQuery = rawQuery.toLowerCase();
        String priorState = priorGeo != null ? String.valueOf(priorGeo.getOrDefault("state", "")).toLowerCase() : "";
        String episodicText = scoredMemories.stream().map(ScoredMemory::memory).reduce("", (a, b) -> a + " " + b).toLowerCase();

        for (CityStop stop : plannedStops) {
            String city = stop.city() == null ? "" : stop.city().trim();
            String stateHint = stop.state() == null ? "" : stop.state().trim();

            if (plannedStops.size() == 1 && !stateHint.isBlank()) {
                String stLower = stateHint.toLowerCase();
                boolean explicitlyNamed = lowerQuery.contains(stLower);
                boolean inMemory = (!priorState.isBlank() && priorState.equals(stLower)) || episodicText.contains(stLower);
                if (!explicitlyNamed && !inMemory) {
                    stateHint = "";
                }
            }
            if (city.isBlank()) {
                continue;
            }

            List<LocationMatch> matches = geoTimeTools.lookupLocation(city);
            if (!matches.isEmpty()) {
                if (plannedStops.size() == 1 && stateHint.isBlank() && (extraction.ambiguous() || matches.size() > 1)) {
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
                        Map<String, Object> disambigSlot = new LinkedHashMap<>();
                        disambigSlot.put("city", city);
                        disambigSlot.put("candidates", candidates);
                        disambigSlot.put("extractorWinner", extraction.extractorName());
                        disambigSlot.put("entityCiLow", extraction.ciLow());

                        stateStore.mergeSlotWithRetry(
                                event.userId(), event.sessionId(), agentName(), "disambiguation", disambigSlot,
                                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "NEEDS_DISAMBIGUATION",
                                        s.query(), s.slots(), s.contributors(), s.updatedAt())
                        );
                        log.info("[{}] Ambiguous city '{}' ({} states, ciLow={}) -> paused at NEEDS_DISAMBIGUATION (session={})",
                                agentName(), city, candidates.size(), extraction.ciLow(), event.sessionId());
                        return;
                    }
                }

                final String effectiveStateHint = stateHint;
                LocationMatch m = matches.stream()
                        .filter(x -> !effectiveStateHint.isBlank() && x.state().equalsIgnoreCase(effectiveStateHint))
                        .findFirst()
                        .orElse(matches.getFirst());
                resolvedCities.add(Map.of(
                        "city", m.city(), "county", m.county(), "state", m.state(),
                        "latitude", m.latitude(), "longitude", m.longitude()
                ));
            }
        }

        if (resolvedCities.isEmpty()) {
            resolvedCities.add(Map.of(
                    "city", "Richmond", "county", "City of Richmond", "state", "Virginia",
                    "latitude", 37.55376, "longitude", -77.46026
            ));
        }

        Map<String, Object> primary = resolvedCities.getFirst();
        Map<String, Object> geoSlot = new LinkedHashMap<>(primary);
        geoSlot.put("cities", resolvedCities);
        geoSlot.put("stopCount", resolvedCities.size());
        geoSlot.put("extractorWinner", extraction.extractorName());
        geoSlot.put("entityConfidence", extraction.confidence());
        geoSlot.put("entityCiLow", extraction.ciLow());
        geoSlot.put("entityCiHigh", extraction.ciHigh());
        geoSlot.put("hitlPolicyKey", extraction.policyKey());

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "geo", geoSlot,
                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "GEO_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt())
        );

        log.info("[{}] Resolved {} stop(s) via {}: {} (session={})", agentName(), resolvedCities.size(),
                extraction.extractorName(),
                resolvedCities.stream().map(c -> c.get("city") + ", " + c.get("state")).toList(), event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_GEO_RESOLVED, agentName(), event.traceparent(), geoSlot
        ));
    }
}
