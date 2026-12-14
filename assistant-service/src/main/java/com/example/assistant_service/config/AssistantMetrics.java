package com.example.assistant_service.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;

@Component
public class AssistantMetrics {

	private final MeterRegistry registry;

	public AssistantMetrics(MeterRegistry registry) {
		this.registry = registry;
	}

	public void recordRequest(String tier, long durationNanos) {
		Counter.builder("assistant_requests_total")
				.tag("tier", tier)
				.register(registry)
				.increment();
		Timer.builder("assistant_latency_seconds")
				.tag("tier", tier)
				.register(registry)
				.record(Duration.ofNanos(Math.max(0L, durationNanos)));
	}

	public void recordFallback(String reason) {
		Counter.builder("assistant_fallbacks_total")
				.tag("reason", reason)
				.register(registry)
				.increment();
	}

	public void recordDroppedId(String type, int count) {
		if (count <= 0) {
			return;
		}
		Counter.builder("assistant_dropped_ids_total")
				.tag("type", type)
				.register(registry)
				.increment(count);
	}

	public void recordLlmTokens(int inputTokens, int outputTokens) {
		if (inputTokens > 0) {
			Counter.builder("assistant_llm_tokens_total")
					.tag("direction", "in")
					.register(registry)
					.increment(inputTokens);
		}
		if (outputTokens > 0) {
			Counter.builder("assistant_llm_tokens_total")
					.tag("direction", "out")
					.register(registry)
					.increment(outputTokens);
		}
	}
}
