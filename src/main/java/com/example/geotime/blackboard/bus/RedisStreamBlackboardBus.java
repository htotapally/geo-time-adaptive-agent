package com.example.geotime.blackboard.bus;

import com.example.geotime.blackboard.model.BlackboardEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

@Component
public class RedisStreamBlackboardBus {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamBlackboardBus.class);
    public static final String GLOBAL_EVENTS_STREAM = "bb:stream:events";
    public static final String WORKER_GROUP = "geotime-blackboard-workers";
    private static final Duration SESSION_STREAM_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisStreamBlackboardBus(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public String sessionStreamKey(String userId, String sessionId) {
        String safeUser = (userId == null || userId.isBlank()) ? "anonymous" : userId;
        return "bb:stream:" + safeUser + ":" + sessionId;
    }

    public void ensureConsumerGroup(String streamKey, String groupName) {
        try {
            redisTemplate.opsForStream().createGroup(streamKey, ReadOffset.from("0"), groupName);
        } catch (Exception e) {
            if (e.getMessage() == null || !e.getMessage().contains("BUSYGROUP")) {
                log.debug("Consumer group init note for {}: {}", streamKey, e.getMessage());
            }
        }
    }

    public RecordId publish(BlackboardEvent event) {
        try {
            String eventJson = objectMapper.writeValueAsString(event);
            String traceparent = !event.traceparent().isBlank() ? event.traceparent() : currentTraceparent();
            Map<String, String> fields = Map.of(
                    "eventId", event.eventId(), "sessionId", event.sessionId(),
                    "userId", event.userId(), "type", event.type(),
                    "sourceAgent", event.sourceAgent(), "traceparent", traceparent,
                    "payload", eventJson
            );
            String perSessionKey = sessionStreamKey(event.userId(), event.sessionId());
            redisTemplate.opsForStream().add(
                    StreamRecords.string(fields).withStreamKey(perSessionKey),
                    XAddOptions.maxlen(500).approximateTrimming(true));
            redisTemplate.expire(perSessionKey, SESSION_STREAM_TTL);

            ensureConsumerGroup(GLOBAL_EVENTS_STREAM, WORKER_GROUP);
            return redisTemplate.opsForStream().add(
                    StreamRecords.string(fields).withStreamKey(GLOBAL_EVENTS_STREAM),
                    XAddOptions.maxlen(5000).approximateTrimming(true));
        } catch (Exception e) {
            throw new IllegalStateException("Failed publishing BlackboardEvent to Redis Stream", e);
        }
    }

    public List<MapRecord<String, String, String>> readBatch(String consumerName, int count, Duration blockTimeout) {
        ensureConsumerGroup(GLOBAL_EVENTS_STREAM, WORKER_GROUP);
        return castRecords(redisTemplate.opsForStream().read(
                Consumer.from(WORKER_GROUP, consumerName),
                StreamReadOptions.empty().count(count).block(blockTimeout),
                StreamOffset.create(GLOBAL_EVENTS_STREAM, ReadOffset.lastConsumed())));
    }

    public long acknowledge(RecordId recordId) {
        Long acked = redisTemplate.opsForStream().acknowledge(GLOBAL_EVENTS_STREAM, WORKER_GROUP, recordId);
        return acked != null ? acked : 0L;
    }

    public List<MapRecord<String, String, String>> reclaimStaleMessages(String recoveryConsumerName, Duration minIdleTime) {
        ensureConsumerGroup(GLOBAL_EVENTS_STREAM, WORKER_GROUP);
        PendingMessages pending = redisTemplate.opsForStream().pending(
                GLOBAL_EVENTS_STREAM, WORKER_GROUP, Range.unbounded(), 100L);
        if (pending.isEmpty()) return List.of();
        RecordId[] staleIds = pending.stream()
                .filter(pm -> pm.getElapsedTimeSinceLastDelivery().compareTo(minIdleTime) >= 0)
                .map(PendingMessage::getId)
                .toArray(RecordId[]::new);
        if (staleIds.length == 0) return List.of();
        return castRecords(redisTemplate.opsForStream().claim(
                GLOBAL_EVENTS_STREAM, WORKER_GROUP, recoveryConsumerName, minIdleTime, staleIds));
    }

    public BlackboardEvent deserialize(MapRecord<String, String, String> record) {
        try {
            return objectMapper.readValue(record.getValue().get("payload"), BlackboardEvent.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed deserializing BlackboardEvent from stream record " + record.getId(), e);
        }
    }

    private List<MapRecord<String, String, String>> castRecords(List<MapRecord<String, Object, Object>> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<MapRecord<String, String, String>> out = new ArrayList<>(raw.size());
        for (MapRecord<String, Object, Object> rec : raw) {
            Map<String, String> strMap = new LinkedHashMap<>();
            rec.getValue().forEach((k, v) -> strMap.put(String.valueOf(k), String.valueOf(v)));
            out.add(StreamRecords.string(strMap).withStreamKey(rec.getStream()).withId(rec.getId()));
        }
        return out;
    }

    private String currentTraceparent() {
        SpanContext ctx = Span.current().getSpanContext();
        return !ctx.isValid() ? "" : "00-" + ctx.getTraceId() + "-" + ctx.getSpanId() + "-" + ctx.getTraceFlags().asHex();
    }
}
