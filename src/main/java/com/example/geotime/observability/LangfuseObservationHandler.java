package com.example.geotime.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.aop.ObservedAspect;
import io.opentelemetry.api.trace.Span;
import org.springframework.stereotype.Component;

import java.util.Arrays;

@Component
public class LangfuseObservationHandler implements ObservationHandler<ObservedAspect.ObservedAspectContext> {

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ObservedAspect.ObservedAspectContext;
    }

    @Override
    public void onStart(ObservedAspect.ObservedAspectContext context) {
        String name = context.getName() != null ? context.getName() : "";
        String obsType = "tool";
        if (name.contains("rag") || name.contains("milvus") || name.contains("alias")) {
            obsType = "retriever";
        } else if (name.contains("agent") || name.contains("orchestrator") || name.contains("route")) {
            obsType = "agent";
        }

        Span span = Span.current();
        span.setAttribute("langfuse.observation.type", obsType);

        Object[] args = context.getProceedingJoinPoint().getArgs();
        if (args != null && args.length > 0) {
            span.setAttribute("langfuse.observation.input", Arrays.toString(args));
        }
    }
}
