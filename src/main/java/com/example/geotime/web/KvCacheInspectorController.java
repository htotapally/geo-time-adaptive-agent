package com.example.geotime.web;

import com.example.geotime.kvcache.KvCacheInspectorService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/kv-cache")
public class KvCacheInspectorController {

    private final KvCacheInspectorService inspectorService;

    public KvCacheInspectorController(KvCacheInspectorService inspectorService) {
        this.inspectorService = inspectorService;
    }

    @PostMapping("/compare")
    public Map<String, Object> compare(@RequestBody Map<String, String> body) {
        String query = body.getOrDefault("query", "Summarize Richmond, Virginia local time and top 3 civic landmarks.");
        return inspectorService.runSideBySideComparison(query);
    }
}
