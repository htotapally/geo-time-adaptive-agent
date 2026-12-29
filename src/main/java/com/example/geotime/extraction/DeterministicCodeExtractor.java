package com.example.geotime.extraction;

import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Order(1)
public class DeterministicCodeExtractor implements EntityExtractor<List<CityStop>> {

    private static final Map<String, CityStop> KNOWN_CODES = Map.ofEntries(
            Map.entry("EWR", new CityStop("Newark", "New Jersey")),
            Map.entry("JFK", new CityStop("New York", "New York")),
            Map.entry("BOS", new CityStop("Boston", "Massachusetts")),
            Map.entry("ATL", new CityStop("Atlanta", "Georgia")),
            Map.entry("DEN", new CityStop("Denver", "Colorado")),
            Map.entry("SEA", new CityStop("Seattle", "Washington")),
            Map.entry("ORD", new CityStop("Chicago", "Illinois")),
            Map.entry("RIC", new CityStop("Richmond", "Virginia")),
            Map.entry("US-EAST-1", new CityStop("Ashburn", "Virginia"))
    );

    private static final Pattern CODE_PATTERN =
            Pattern.compile("\\b(EWR|JFK|BOS|ATL|DEN|SEA|ORD|RIC|us-east-1)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern MUTATION_PATTERN =
            Pattern.compile("\\b(update|reroute|transfer|lock|mutate|change|migrate|set)\\b", Pattern.CASE_INSENSITIVE);

    @Override
    public ExtractionResult<List<CityStop>> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        String policyKey = MUTATION_PATTERN.matcher(query).find() ? "STRICT_MUTATION" : "DEFAULT_ADVISORY";
        Matcher matcher = CODE_PATTERN.matcher(query);

        if (matcher.find()) {
            String code = matcher.group(1).toUpperCase(Locale.ROOT);
            // Short-circuit only for single-code queries; multi-code routes pass through to SpringAiRouteExtractor
            if (!matcher.find()) {
                CityStop stop = KNOWN_CODES.get(code);
                return ExtractionResult.confident(name(), List.of(stop), 0.98, 0.94, 0.99, policyKey);
            }
        }
        return ExtractionResult.confident(name(), List.of(), 0.15, 0.05, 0.25, policyKey);
    }
}
