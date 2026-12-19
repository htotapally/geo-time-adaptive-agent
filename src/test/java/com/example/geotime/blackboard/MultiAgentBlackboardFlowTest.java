package com.example.geotime.blackboard;

import com.example.geotime.blackboard.agent.GeoResolverAgent;
import com.example.geotime.blackboard.agent.SightseeingAgent;
import org.springframework.web.client.RestClient;
import com.example.geotime.blackboard.agent.SynthesizerAgent;
import com.example.geotime.blackboard.agent.TimeZoneAgent;
import com.example.geotime.blackboard.bus.BlackboardWorkerLoop;
import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.tools.GeoTimeTools;
import com.example.geotime.model.LocationMatch;
import com.example.geotime.tools.GeoTimeTools.TimeApiZoneResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MultiAgentBlackboardFlowTest {

    private BlackboardStateStore stateStore;
    private RedisStreamBlackboardBus streamBus;
    private BlackboardWorkerLoop workerLoop;

    @BeforeEach
    void setUp() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory("localhost", 6379);
        factory.afterPropertiesSet();
        StringRedisTemplate redisTemplate = new StringRedisTemplate(factory);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        stateStore = new BlackboardStateStore(redisTemplate, mapper);
        streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper);

        GeoTimeTools mockTools = mock(GeoTimeTools.class);
        when(mockTools.lookupLocation("Richmond")).thenReturn(List.of(
                new LocationMatch("Richmond", "Richmond City", "Virginia", 37.5407, -77.4360, false)
        ));
        when(mockTools.getTimeZone(37.5407, -77.4360, "Virginia", "Richmond City"))
                .thenReturn(new TimeApiZoneResponse("America/New_York"));

        workerLoop = new BlackboardWorkerLoop(
                streamBus,
                List.of(
                        new GeoResolverAgent(mockTools, stateStore, streamBus),
                        new TimeZoneAgent(mockTools, stateStore, streamBus),
                        new SightseeingAgent(stateStore, streamBus, mapper, RestClient.builder()),
                        new SynthesizerAgent(stateStore, streamBus)
                ),
                true
        );
        workerLoop.start();
    }

    @AfterEach
    void tearDown() {
        if (workerLoop != null) {
            workerLoop.stop();
        }
    }

    @Test
    void autonomousAgentsCollaborateViaRedisStreamsToResolveSession() throws Exception {
        String sessionId = "bb-e2e-" + UUID.randomUUID();
        stateStore.initialize("user-123", sessionId, "What time is it in Richmond, Virginia?");

        streamBus.publish(BlackboardEvent.of(
                sessionId, "user-123", GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "TestIngress", "", Map.of("query", "What time is it in Richmond, Virginia?")
        ));

        BlackboardState resolved = null;
        for (int i = 0; i < 80; i++) {
            BlackboardState current = stateStore.load("user-123", sessionId).orElseThrow();
            if ("RESOLVED".equals(current.status())) {
                resolved = current;
                break;
            }
            Thread.sleep(100);
        }

        assertThat(resolved).isNotNull();
        assertThat(resolved.status()).isEqualTo("RESOLVED");
        assertThat(resolved.version()).isGreaterThanOrEqualTo(4L);
        assertThat(resolved.contributors()).contains("GeoResolverAgent", "TimeZoneAgent", "SightseeingAgent", "SynthesizerAgent");
        assertThat(resolved.slots()).containsKeys("geo", "time", "synthesis");
    }
}
