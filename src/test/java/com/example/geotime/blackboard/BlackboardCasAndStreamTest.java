package com.example.geotime.blackboard;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.blackboard.store.OptimisticLockConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class BlackboardCasAndStreamTest {

    private BlackboardStateStore stateStore;
    private RedisStreamBlackboardBus streamBus;

    @BeforeEach
    void setUp() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory("localhost", 6379);
        factory.afterPropertiesSet();
        StringRedisTemplate redisTemplate = new StringRedisTemplate(factory);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        stateStore = new BlackboardStateStore(redisTemplate, mapper);
        streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper);
    }

    @Test
    void luaCompareAndSwapPreventsConcurrentMemoryCorruption() {
        String sessionId = "sess-" + UUID.randomUUID();
        BlackboardState v1 = stateStore.initialize("user-123", sessionId, "What time is it in Richmond?");
        assertThat(v1.version()).isEqualTo(1L);

        BlackboardState v2 = stateStore.compareAndSwap(1L, new BlackboardState(
                sessionId, "user-123", 1L, "IN_PROGRESS", v1.query(),
                Map.of("city", "Richmond, VA"), List.of("GeoResolverAgent"), v1.updatedAt()
        ));
        assertThat(v2.version()).isEqualTo(2L);

        assertThatThrownBy(() -> stateStore.compareAndSwap(1L, new BlackboardState(
                sessionId, "user-123", 1L, "IN_PROGRESS", v1.query(),
                Map.of("timezone", "America/New_York"), List.of("TimeZoneAgent"), v1.updatedAt()
        ))).isInstanceOf(OptimisticLockConflictException.class);

        BlackboardState v3 = stateStore.mergeSlotWithRetry(
                "user-123", sessionId, "TimeZoneAgent", "timezone", "America/New_York", s -> s
        );
        assertThat(v3.version()).isEqualTo(3L);
        assertThat(v3.slots()).containsEntry("city", "Richmond, VA").containsEntry("timezone", "America/New_York");
        assertThat(v3.contributors()).containsExactly("GeoResolverAgent", "TimeZoneAgent");
    }

    @Test
    void redisStreamPublishesAndReclaimsCrashedWorkerMessages() throws Exception {
        String sessionId = "sess-" + UUID.randomUUID();
        BlackboardEvent event = BlackboardEvent.of(
                sessionId, "user-123", "GEO_TIME_QUERY_RECEIVED", "IngressController",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                Map.of("query", "Richmond, VA")
        );

        streamBus.publish(event);
        List<MapRecord<String, String, String>> batch = streamBus.readBatch("crashed-worker-1", 10, Duration.ofMillis(200));
        assertThat(batch).isNotEmpty();

        Thread.sleep(60);
        List<MapRecord<String, String, String>> reclaimed = streamBus.reclaimStaleMessages("healthy-worker-2", Duration.ofMillis(30));
        assertThat(reclaimed).isNotEmpty();

        BlackboardEvent recovered = streamBus.deserialize(reclaimed.getLast());
        assertThat(recovered.userId()).isEqualTo("user-123");
        assertThat(recovered.traceparent()).startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736");
        streamBus.acknowledge(reclaimed.getLast().getId());
    }
}
