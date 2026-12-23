package com.example.assistant_service.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("assistant")
public record AssistantProperties(
		Clients clients,
		Internal internal,
		Llm llm,
		Limits limits,
		Knowledge knowledge) {

	public AssistantProperties {
		clients = clients == null ? new Clients("", "", "", "", "", "", "", 1000, 1500, 2000, 3500) : clients;
		internal = internal == null ? new Internal("") : internal;
		llm = llm == null ? new Llm("gemini", true, "gemini-3.5-flash-lite", "", "https://generativelanguage.googleapis.com", "minimal", -1, 700, 20000, 2, 16) : llm;
		limits = limits == null ? new Limits(500, 6, 1000, 10, 10, 30, Duration.ZERO, Duration.ofSeconds(5), 50, 200) : limits;
		knowledge = knowledge == null ? new Knowledge("") : knowledge;
	}

	public record Clients(
			String identityUrl,
			String productUrl,
			String cartUrl,
			String orderUrl,
			String paymentUrl,
			String financeUrl,
			String notificationUrl,
			int connectTimeoutMs,
			int productReadTimeoutMs,
			int identityReadTimeoutMs,
			int activityReadTimeoutMs) {

		public Clients {
			if (activityReadTimeoutMs <= 0) {
				activityReadTimeoutMs = 3500;
			}
		}
	}

	public record Internal(String serviceToken) {}

	public record Llm(
			String provider,
			boolean enabled,
			String model,
			String apiKey,
			String baseUrl,
			String thinkingLevel,
			int thinkingBudget,
			int maxOutputTokens,
			long turnTimeoutMs,
			int maxToolRounds,
			int maxConcurrent) {}

	public record Limits(
			int maxMessageChars,
			int maxHistoryTurns,
			int maxTurnChars,
			int maxShownProductIds,
			int ratePerMinute,
			int dailyLlmQuota,
			Duration sessionTtl,
			Duration configCacheTtl,
			int maxSessionsPerUser,
			int maxStoredMessagesPerSession) {

		public Limits {
			if (sessionTtl == null) {
				sessionTtl = Duration.ZERO;
			}
			if (maxSessionsPerUser <= 0) {
				maxSessionsPerUser = 50;
			}
			if (maxStoredMessagesPerSession <= 0) {
				maxStoredMessagesPerSession = 200;
			}
		}
	}

	public record Knowledge(String basePath) {}
}
