package com.example.geotime.resolution;

import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.resolution.CompositeEntity;
import com.example.geotime.extraction.CityStop;
import com.example.geotime.tools.GeoTimeTools;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class GeoRouteResolutionConfig {

    @Bean
    public EntityExtractor<CompositeEntity<GeoRouteCore>> geoRouteEntityExtractor(
            List<EntityExtractor<List<CityStop>>> cityStopExtractors,
            GeoTimeTools geoTimeTools
    ) {
        return new GeoRouteEntityExtractorAdapter(cityStopExtractors, geoTimeTools);
    }
}
