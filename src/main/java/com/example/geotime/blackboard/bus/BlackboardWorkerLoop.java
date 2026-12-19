package com.example.geotime.blackboard.bus;

import com.example.geotime.blackboard.agent.BlackboardAgent;
import com.example.geotime.blackboard.model.BlackboardEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class BlackboardWorkerLoop implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BlackboardWorkerLoop.class);

    private final RedisStreamBlackboardBus streamBus;
    private final List<BlackboardAgent> agents;
    private final boolean enabled;
    private final String consumerName;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread workerThread;

    public BlackboardWorkerLoop(
            RedisStreamBlackboardBus streamBus,
            List<BlackboardAgent> agents,
            @Value("${blackboard.worker.enabled:true}") boolean enabled
    ) {
        this.streamBus = streamBus;
        this.agents = agents;
        this.enabled = enabled;
        this.consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Override
    public void start() {
        if (!enabled || !running.compareAndSet(false, true)) {
            return;
        }
        workerThread = Thread.ofVirtual().name("bb-stream-loop-" + consumerName).start(this::runLoop);
        log.info("Started BlackboardWorkerLoop consumer={} with {} agents", consumerName, agents.size());
    }

    @Override
    public void stop() {
        running.set(false);
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void runLoop() {
        long lastReclaimMs = 0L;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                long now = System.currentTimeMillis();
                if (now - lastReclaimMs > 5000L) {
                    lastReclaimMs = now;
                    List<MapRecord<String, String, String>> stale =
                            streamBus.reclaimStaleMessages(consumerName, Duration.ofSeconds(10));
                    for (MapRecord<String, String, String> record : stale) {
                        dispatchRecord(record);
                    }
                }

                List<MapRecord<String, String, String>> batch =
                        streamBus.readBatch(consumerName, 16, Duration.ofMillis(250));
                for (MapRecord<String, String, String> record : batch) {
                    dispatchRecord(record);
                }
            } catch (Exception e) {
                if (running.get()) {
                    log.warn("BlackboardWorkerLoop iteration warning: {}", e.getMessage());
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    public void dispatchRecord(MapRecord<String, String, String> record) {
        try {
            BlackboardEvent event = streamBus.deserialize(record);
            for (BlackboardAgent agent : agents) {
                if (agent.supportsEventType(event.type())) {
                    agent.onEvent(event);
                }
            }
            streamBus.acknowledge(record.getId());
        } catch (Exception e) {
            log.error("Failed processing Blackboard stream record id={}: {}", record.getId(), e.getMessage(), e);
        }
    }
}
