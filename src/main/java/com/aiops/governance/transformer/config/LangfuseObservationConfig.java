package com.aiops.governance.transformer.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.aop.ObservedAspect;
import io.opentelemetry.api.trace.Span;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LangfuseObservationConfig {

    @Bean
    public ObservedAspect observedAspect(ObservationRegistry registry) {
        return new ObservedAspect(registry);
    }

    @Bean
    public ObservationHandler<ObservedAspect.ObservedAspectContext> langfuseObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public void onStart(ObservedAspect.ObservedAspectContext context) {
                Span span = Span.current();
                if (!span.getSpanContext().isValid()) return;

                String name = context.getContextualName() != null
                        ? context.getContextualName()
                        : context.getName();

                String obsType = inferObservationType(name);
                span.setAttribute("langfuse.observation.type", obsType);

                Object[] args = context.getProceedingJoinPoint().getArgs();
                if (args != null && args.length > 0) {
                    span.setAttribute("langfuse.observation.input", truncate(java.util.Arrays.toString(args), 4000));
                }
            }

            @Override
            public void onStop(ObservedAspect.ObservedAspectContext context) {
                Span span = Span.current();
                if (!span.getSpanContext().isValid()) return;

                if (context.getError() != null) {
                    span.setAttribute("langfuse.observation.level", "ERROR");
                    span.setAttribute("langfuse.observation.status_message", context.getError().getMessage());
                }
            }

            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ObservedAspect.ObservedAspectContext;
            }

            private String inferObservationType(String name) {
                if (name == null) return "span";
                String lower = name.toLowerCase();
                if (lower.contains("retriever") || lower.contains("knowledge")) return "retriever";
                if (lower.contains("verifier") || lower.contains("sanitizer") || lower.contains("maven") || lower.contains("ast")) return "tool";
                if (lower.contains("agent") || lower.contains("generator") || lower.contains("transformer")) return "agent";
                return "span";
            }

            private String truncate(String s, int max) {
                return (s != null && s.length() > max) ? s.substring(0, max) + "...[truncated]" : s;
            }
        };
    }
}
