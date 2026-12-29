package com.example.geotime.extraction;

import com.aiops.context.extraction.CompositeEntityExtractor;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GeoEntityExtractorEnsembleTest {

    @Test
    void cascadeShortCircuitsOnDeterministicIataCode() {
        GeoTimeTools mockTools = mock(GeoTimeTools.class);
        var ensemble = new CompositeEntityExtractor<>(
                List.<EntityExtractor<List<CityStop>>>of(
                        new DeterministicCodeExtractor(),
                        new GeoToolsCatalogExtractor(mockTools)
                ),
                CompositeEntityExtractor.Mode.CASCADE,
                0.88
        );

        ExtractionResult<List<CityStop>> result = ensemble.extract(
                "Set my preferred international departure airport to EWR.",
                List.of(),
                Map.of()
        );

        assertThat(result.extractorName()).isEqualTo("DeterministicCodeExtractor");
        assertThat(result.ciLow()).isGreaterThanOrEqualTo(0.94);
        assertThat(result.ambiguous()).isFalse();
        assertThat(result.entities()).containsExactly(new CityStop("Newark", "New Jersey"));
        assertThat(result.policyKey()).isEqualTo("STRICT_MUTATION");
    }

    @Test
    void detectsAmbiguousPortlandMutationForStrictHitl() {
        GeoTimeTools mockTools = mock(GeoTimeTools.class);
        LocationMatch portlandOr = mock(LocationMatch.class);
        when(portlandOr.state()).thenReturn("Oregon");
        LocationMatch portlandMe = mock(LocationMatch.class);
        when(portlandMe.state()).thenReturn("Maine");

        when(mockTools.lookupLocation("Portland")).thenReturn(List.of(portlandOr, portlandMe));

        var ensemble = new CompositeEntityExtractor<>(
                List.<EntityExtractor<List<CityStop>>>of(
                        new DeterministicCodeExtractor(),
                        new GeoToolsCatalogExtractor(mockTools)
                ),
                CompositeEntityExtractor.Mode.CASCADE,
                0.88
        );

        ExtractionResult<List<CityStop>> result = ensemble.extract(
                "Portland",
                List.of(),
                Map.of()
        );

        assertThat(result.extractorName()).isEqualTo("GeoToolsCatalogExtractor");
        assertThat(result.ambiguous()).isTrue();
        assertThat(result.ciLow()).isLessThan(0.50);
        assertThat(result.candidateLabels()).containsExactly("Portland, Maine", "Portland, Oregon");
    }
}

