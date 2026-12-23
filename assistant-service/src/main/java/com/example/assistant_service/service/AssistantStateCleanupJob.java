package com.example.assistant_service.service;

import com.example.assistant_service.config.AssistantMaintenanceProperties;
import com.example.assistant_service.repository.AssistantStore;
import com.example.assistant_service.repository.AssistantStore.CleanupStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically purges stale ephemeral state in schema {@code assistant}:
 * old per-minute rate-limit buckets, historical daily LLM quota rows,
 * expired sessions, and orphaned 0-turn sessions past the grace window.
 */
@Component
public class AssistantStateCleanupJob {

	private static final Logger log = LoggerFactory.getLogger(AssistantStateCleanupJob.class);

	private final AssistantStore store;
	private final AssistantMaintenanceProperties properties;

	public AssistantStateCleanupJob(AssistantStore store, AssistantMaintenanceProperties properties) {
		this.store = store;
		this.properties = properties;
	}

	@Scheduled(cron = "${assistant.maintenance.cleanup-cron:0 15 * * * *}")
	public void scheduledCleanup() {
		if (!properties.enabled()) {
			return;
		}
		try {
			CleanupStats stats = runCleanupNow();
			if (stats.totalDeleted() > 0) {
				log.info("assistant.cleanup rateBuckets={} dailyQuotas={} expiredSessions={} emptySessions={}",
						stats.deletedRateLimitBuckets(),
						stats.deletedDailyQuotas(),
						stats.deletedExpiredSessions(),
						stats.deletedEmptySessions());
			}
			else {
				log.debug("assistant.cleanup nothing to purge");
			}
		}
		catch (RuntimeException ex) {
			log.warn("assistant.cleanup failed: {}", ex.getMessage());
		}
	}

	public CleanupStats runCleanupNow() {
		return store.cleanupStaleState(
				properties.rateLimitRetention(),
				properties.quotaRetentionDays(),
				properties.emptySessionGrace());
	}
}
