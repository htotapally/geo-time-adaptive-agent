package com.example.geotime.resolution;

import com.aiops.context.resolution.CompositeEntity;
import com.aiops.context.resolution.DomainResolutionPlugin;
import com.aiops.context.resolution.InvariantValidator;
import com.example.geotime.resolution.GeoRouteCore.ResolvedStop;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain plugin encapsulating geographic route blocking keys, non-monotonic multi-stop
 * merge semantics, and neuro-symbolic route invariants.
 */
@Component
public class GeoRouteResolutionPlugin implements DomainResolutionPlugin<GeoRouteCore> {

    public static final String DOMAIN_TYPE = "geo.route";

    @Override
    public String domainType() {
        return DOMAIN_TYPE;
    }

    @Override
    public Class<GeoRouteCore> coreSchemaType() {
        return GeoRouteCore.class;
    }

    @Override
    public Map<String, Object> blockingKeys(GeoRouteCore core) {
        if (core == null || core.primaryCity() == null) {
            return Map.of();
        }
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("routeScope", "session-itinerary");
        keys.put("primaryCity", core.primaryCity().toLowerCase());
        return keys;
    }

    @Override
    public CompositeEntity<GeoRouteCore> merge(
            CompositeEntity<GeoRouteCore> existing,
            CompositeEntity<GeoRouteCore> incoming
    ) {
        // Non-monotonic belief revision: if incoming has a newer validFrom/assertedAt and specifies
        // a full multi-stop route, it supersedes the old route; if it specifies a single leg update
        // starting from the same origin, append/replace the tail stop.
        GeoRouteCore oldCore = existing.coreSchema();
        GeoRouteCore newCore = incoming.coreSchema();

        List<ResolvedStop> mergedStops;
        if (newCore.stops().size() > 1 || oldCore.stops().isEmpty()) {
            mergedStops = newCore.stops();
        } else if (oldCore.stops().size() > 1 && newCore.stops().size() == 1) {
            mergedStops = new ArrayList<>(oldCore.stops());
            ResolvedStop replacement = newCore.stops().getFirst();
            mergedStops.set(mergedStops.size() - 1, replacement);
            // Collapse trailing duplicate if previous waypoint already matched replacement
            while (mergedStops.size() > 1
                    && mergedStops.get(mergedStops.size() - 2).city().equalsIgnoreCase(replacement.city())
                    && mergedStops.get(mergedStops.size() - 2).state().equalsIgnoreCase(replacement.state())) {
                mergedStops.remove(mergedStops.size() - 1);
            }
        } else {
            mergedStops = newCore.stops();
        }

        ResolvedStop primary = mergedStops.getFirst();
        GeoRouteCore mergedCore = new GeoRouteCore(
                List.copyOf(mergedStops),
                primary.city(),
                primary.state(),
                newCore.extractorWinner()
        );

        return new CompositeEntity<>(
                existing.entityId(),
                DOMAIN_TYPE,
                CompositeEntity.EntityStatus.PROPOSED,
                mergedCore,
                CompositeEntity.mergeOverflow(existing.overflowContext(), incoming.overflowContext()),
                Math.min(existing.confidence(), incoming.confidence()),
                Instant.now(),
                incoming.validFrom(),
                CompositeEntity.mergeProvenance(existing.provenance(), incoming.provenance())
        );
    }

    @Override
    public InvariantValidator<GeoRouteCore> validator() {
        return candidate -> {
            List<String> violations = new ArrayList<>();
            GeoRouteCore core = candidate.coreSchema();
            if (core == null || core.stops() == null || core.stops().isEmpty()) {
                violations.add("Route must contain at least one resolved stop.");
                return violations;
            }
            // Reject consecutive identical stops (e.g., Seattle -> Seattle transit leg)
            for (int i = 1; i < core.stops().size(); i++) {
                ResolvedStop prev = core.stops().get(i - 1);
                ResolvedStop curr = core.stops().get(i);
                if (prev.city().equalsIgnoreCase(curr.city())
                        && prev.state().equalsIgnoreCase(curr.state())) {
                    violations.add("Consecutive duplicate route stop detected: "
                            + curr.city() + ", " + curr.state());
                }
            }
            return violations;
        };
    }
    
    @Override
    public ResolutionThresholds thresholds() {
        return new ResolutionThresholds(0.15, 0.05);
    }   
}
