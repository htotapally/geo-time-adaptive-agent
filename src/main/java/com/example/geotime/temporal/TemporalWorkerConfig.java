package com.example.geotime.temporal;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.atomic.AtomicBoolean;

@Configuration
@ConditionalOnProperty(name = "temporal.enabled", havingValue = "true", matchIfMissing = true)
public class TemporalWorkerConfig implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(TemporalWorkerConfig.class);
    public static final String TASK_QUEUE = "GEOTIME_BLACKBOARD_TASK_QUEUE";

    private final String temporalTarget;
    private final String namespace;
    private final BlackboardTemporalActivitiesImpl activities;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private WorkerFactory workerFactory;

    public TemporalWorkerConfig(
            @Value("${temporal.target:localhost:7233}") String temporalTarget,
            @Value("${temporal.namespace:default}") String namespace,
            BlackboardTemporalActivitiesImpl activities
    ) {
        this.temporalTarget = temporalTarget;
        this.namespace = namespace;
        this.activities = activities;
    }

    @Bean
    public WorkflowClient workflowClient() {
        WorkflowServiceStubs stubs = WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder().setTarget(temporalTarget).build()
        );
        WorkflowClient client = WorkflowClient.newInstance(
                stubs,
                WorkflowClientOptions.newBuilder().setNamespace(namespace).build()
        );
        this.workerFactory = WorkerFactory.newInstance(client);
        Worker worker = workerFactory.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(GeoTimeBlackboardWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        return client;
    }

    @Override
    public void start() {
        if (workerFactory != null && running.compareAndSet(false, true)) {
            workerFactory.start();
            log.info("Started Temporal Worker on target={} namespace={} queue={}", temporalTarget, namespace, TASK_QUEUE);
        }
    }

    @Override
    public void stop() {
        if (workerFactory != null && running.compareAndSet(true, false)) {
            workerFactory.shutdown();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
