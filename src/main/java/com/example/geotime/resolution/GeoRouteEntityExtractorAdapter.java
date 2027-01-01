package com.example.geotime.resolution;

import com.aiops.context.extraction.CompositeEntityExtractor;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.aiops.context.resolution.CompositeEntity;
import com.example.geotime.extraction.CityStop;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.resolution.GeoRouteCore.ResolvedStop;
import com.example.geotime.tools.GeoTimeTools;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridges geo-time-mcp-server's existing 3-tier EntityExtractor<List<CityStop>> ensemble
 * into the generic CompositeEntity<GeoRouteCore> contract required by CompositeEntityResolutionAgent.
 */
public class GeoRouteEntityExtractorAdapter implements EntityExtractor<CompositeEntity<GeoRouteCore>> {

    private final CompositeEntityExtractor<List<CityStop>> delegate;
    private final GeoTimeTools geoTimeTools;

    public GeoRouteEntityExtractorAdapter(
            List<EntityExtractor<List<CityStop>>> extractors,
            GeoTimeTools geoTimeTools
    ) {
        this.delegate = new CompositeEntityExtractor<>(
                extractors,
                CompositeEntityExtractor.Mode.CASCADE,
                0.88
        );
        this.geoTimeTools = geoTimeTools;
    }

    @Override
    public String name() {
        return "GeoRouteEntityExtractorAdapter(" + delegate.name() + ")";
    }

    @Override
    @SuppressWarnings("unchecked")
    public ExtractionResult<CompositeEntity<GeoRouteCore>> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        ExtractionResult<List<CityStop>> raw = delegate.extract(query, memories, currentSlots);
        List<CityStop> plannedStops = (raw.entities() == null || raw.entities().isEmpty())
                ? List.of(new CityStop("Richmond", "Virginia"))
                : raw.entities();

        Map<String, Object> priorGeo = (Map<String, Object>) currentSlots.getOrDefault("priorGeo", currentSlots.get("geo"));
        String priorState = priorGeo != null ? String.valueOf(priorGeo.getOrDefault("state", "")).toLowerCase() : "";
        String episodicText = memories.stream()
                .map(ScoredMemory::memory)
                .reduce("", (a, b) -> a + " " + b)
                .toLowerCase();
        String lowerQuery = query == null ? "" : query.toLowerCase();

        List<ResolvedStop> resolvedStops = new ArrayList<>();
        List<String> disambiguationCandidates = new ArrayList<>(raw.candidateLabels());
        boolean ambiguous = raw.ambiguous();

        for (CityStop stop : plannedStops) {
            String city = stop.city() == null ? "" : stop.city().trim();
            String stateHint = stop.state() == null ? "" : stop.state().trim();

            if (plannedStops.size() == 1 && !stateHint.isBlank() && raw.ciLow() < 0.90) {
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
                if (plannedStops.size() == 1 && stateHint.isBlank() && (ambiguous || matches.size() > 1)) {
                    Map<String, LocationMatch> byState = new LinkedHashMap<>();
                    for (LocationMatch m : matches) {
                        if (m.state() != null && !m.state().isBlank() && !m.state().equalsIgnoreCase("Unknown State")) {
                            byState.putIfAbsent(m.state(), m);
                        }
                    }
                    if (byState.size() > 1) {
                        ambiguous = true;
                        byState.values().forEach(m -> disambiguationCandidates.add(m.city() + ", " + m.state()));
                    }
                }

                final String effectiveStateHint = stateHint;
                LocationMatch chosen = matches.stream()
                        .filter(x -> !effectiveStateHint.isBlank() && x.state().equalsIgnoreCase(effectiveStateHint))
                        .findFirst()
                        .orElse(matches.getFirst());

                resolvedStops.add(new ResolvedStop(
                        chosen.city(), chosen.county(), chosen.state(),
                        chosen.latitude(), chosen.longitude()
                ));
            }
        }

        if (resolvedStops.isEmpty()) {
            resolvedStops.add(new ResolvedStop(
                    "Richmond", "City of Richmond", "Virginia", 37.55376, -77.46026
            ));
        }

        ResolvedStop primary = resolvedStops.getFirst();
        GeoRouteCore core = new GeoRouteCore(
                List.copyOf(resolvedStops),
                primary.city(),
                primary.state(),
                raw.extractorName()
        );

        CompositeEntity<GeoRouteCore> composite = CompositeEntity.proposed(
                GeoRouteResolutionPlugin.DOMAIN_TYPE,
                core,
                List.of("query:" + query),
                ambiguous ? Math.min(raw.ciLow(), 0.55) : raw.ciLow(),
                Instant.now(),
                Map.of("extractorWinner", raw.extractorName())
        );

        if (ambiguous) {
            double clampedCi = Math.min(raw.ciLow(), 0.55);
            return ExtractionResult.ambiguous(
                    raw.extractorName(),
                    composite,
                    raw.confidence(),
                    clampedCi,
                    raw.ciHigh(),
                    List.copyOf(disambiguationCandidates),
                    raw.policyKey() != null ? raw.policyKey() : "STRICT_MUTATION"
            );
        }

        return ExtractionResult.confident(
                raw.extractorName(),
                composite,
                raw.confidence(),
                raw.ciLow(),
                raw.ciHigh(),
                raw.policyKey() != null ? raw.policyKey() : "DEFAULT_ADVISORY"
        );
    }
}
