package com.example.geotime.extraction;

import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@Order(2)
public class GeoToolsCatalogExtractor implements EntityExtractor<List<CityStop>> {

    private static final Pattern DIRECT_CITY_PATTERN =
            Pattern.compile("^(?:weather|time|timezone|forecast|info)?\\s*(?:in|for|at)?\\s*([A-Z][a-zA-Z]+(?:\\s+[A-Z][a-zA-Z]+)?)[?.!]*$");

    private static final Pattern MUTATION_PATTERN =
            Pattern.compile("\\b(update|reroute|transfer|lock|mutate|change|migrate|set)\\b", Pattern.CASE_INSENSITIVE);

    private final GeoTimeTools geoTimeTools;

    public GeoToolsCatalogExtractor(GeoTimeTools geoTimeTools) {
        this.geoTimeTools = geoTimeTools;
    }

    @Override
    public ExtractionResult<List<CityStop>> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        String policyKey = MUTATION_PATTERN.matcher(query).find() ? "STRICT_MUTATION" : "DEFAULT_ADVISORY";
        Matcher m = DIRECT_CITY_PATTERN.matcher(query.trim());

        if (m.find()) {
            String candidateCity = m.group(1).trim();
            List<LocationMatch> matches = geoTimeTools.lookupLocation(candidateCity);
            Set<String> distinctStates = matches.stream()
                    .map(LocationMatch::state)
                    .filter(s -> s != null && !s.isBlank() && !"Unknown State".equalsIgnoreCase(s))
                    .collect(Collectors.toSet());

            if (distinctStates.size() == 1) {
                String state = distinctStates.iterator().next();
                return ExtractionResult.confident(
                        name(), List.of(new CityStop(candidateCity, state)), 0.93, 0.89, 0.97, policyKey
                );
            } else if (distinctStates.size() > 1) {
                List<String> candidates = distinctStates.stream()
                        .map(st -> candidateCity + ", " + st)
                        .sorted()
                        .toList();
                return ExtractionResult.ambiguous(
                        name(), List.of(new CityStop(candidateCity, "")), 0.50, 0.40, 0.60, candidates, policyKey
                );
            }
        }

        return ExtractionResult.confident(name(), List.of(), 0.20, 0.10, 0.30, policyKey);
    }
}
