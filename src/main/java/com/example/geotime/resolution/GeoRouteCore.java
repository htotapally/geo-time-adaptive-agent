package com.example.geotime.resolution;

import com.example.geotime.extraction.CityStop;
import java.util.List;

/**
 * Strict coreSchema for resolved multi-stop geographic routes.
 */
public record GeoRouteCore(
        List<ResolvedStop> stops,
        String primaryCity,
        String primaryState,
        String extractorWinner
) {
    public record ResolvedStop(
            String city,
            String county,
            String state,
            double latitude,
            double longitude
    ) {}

    public List<CityStop> toCityStops() {
        return stops == null
                ? List.of()
                : stops.stream().map(s -> new CityStop(s.city(), s.state())).toList();
    }
}
