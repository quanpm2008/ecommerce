package com.example.assistant_service.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("assistant.maintenance")
public record AssistantMaintenanceProperties(
		boolean enabled,
		String cleanupCron,
		Duration rateLimitRetention,
		int quotaRetentionDays,
		Duration emptySessionGrace) {

	public AssistantMaintenanceProperties {
		if (cleanupCron == null || cleanupCron.isBlank()) {
			cleanupCron = "0 15 * * * *";
		}
		if (rateLimitRetention == null || rateLimitRetention.isNegative() || rateLimitRetention.isZero()) {
			rateLimitRetention = Duration.ofHours(2);
		}
		if (quotaRetentionDays <= 0) {
			quotaRetentionDays = 30;
		}
		if (emptySessionGrace == null || emptySessionGrace.isNegative() || emptySessionGrace.isZero()) {
			emptySessionGrace = Duration.ofHours(1);
		}
	}
}
