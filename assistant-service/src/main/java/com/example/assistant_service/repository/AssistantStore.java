package com.example.assistant_service.repository;

import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import com.example.assistant_service.config.AssistantProperties;
import com.example.assistant_service.dto.AssistantDtos.TurnView;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class AssistantStore {

	private static final ZoneId GMT_PLUS_7 = ZoneId.of("Asia/Ho_Chi_Minh");

	private final JdbcTemplate jdbc;
	private final Clock clock;
	private final JsonMapper json;
	private final AssistantProperties properties;
	private final AtomicReference<CachedConfigFlag> llmEnabledCache = new AtomicReference<>();

	public AssistantStore(JdbcTemplate jdbc, Clock clock, JsonMapper json, AssistantProperties properties) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.json = json;
		this.properties = properties;
	}

	@Transactional
	public boolean tryConsumeRateLimit(UUID userId, int maxPerMinute) {
		long windowMinute = clock.instant().getEpochSecond() / 60L;
		List<Integer> updated = jdbc.query("""
				INSERT INTO user_rate_limit_buckets (user_id, window_minute, request_count)
				VALUES (?, ?, 1)
				ON CONFLICT (user_id, window_minute) DO UPDATE
				SET request_count = user_rate_limit_buckets.request_count + 1
				WHERE user_rate_limit_buckets.request_count < ?
				RETURNING request_count
				""", (rs, rowNum) -> rs.getInt(1), userId, windowMinute, maxPerMinute);
		return !updated.isEmpty();
	}

	@Transactional
	public boolean tryConsumeDailyLlmQuota(UUID userId, int maxPerDay) {
		LocalDate todayGmt7 = LocalDate.now(clock.withZone(GMT_PLUS_7));
		List<Integer> updated = jdbc.query("""
				INSERT INTO assistant_daily_quota (user_id, usage_date, llm_calls)
				VALUES (?, ?, 1)
				ON CONFLICT (user_id, usage_date) DO UPDATE
				SET llm_calls = assistant_daily_quota.llm_calls + 1
				WHERE assistant_daily_quota.llm_calls < ?
				RETURNING llm_calls
				""", (rs, rowNum) -> rs.getInt(1), userId, Date.valueOf(todayGmt7), maxPerDay);
		return !updated.isEmpty();
	}

	public boolean isLlmEnabled() {
		if (!properties.llm().enabled() || "off".equalsIgnoreCase(properties.llm().provider())) {
			return false;
		}
		Instant now = clock.instant();
		CachedConfigFlag cached = llmEnabledCache.get();
		if (cached != null && cached.expiresAt().isAfter(now)) {
			return cached.enabled();
		}
		List<String> values = jdbc.query(
				"SELECT config_value FROM assistant_runtime_config WHERE config_key = 'llm_enabled'",
				(rs, rowNum) -> rs.getString(1));
		boolean enabled = values.isEmpty() || !"false".equalsIgnoreCase(values.getFirst().strip());
		llmEnabledCache.set(new CachedConfigFlag(enabled, now.plus(properties.limits().configCacheTtl())));
		return enabled;
	}

	@Transactional
	public void setLlmEnabled(boolean enabled) {
		Instant now = clock.instant();
		jdbc.update("""
				INSERT INTO assistant_runtime_config (config_key, config_value, updated_at)
				VALUES ('llm_enabled', ?, ?)
				ON CONFLICT (config_key) DO UPDATE
				SET config_value = EXCLUDED.config_value, updated_at = EXCLUDED.updated_at
				""", Boolean.toString(enabled), Timestamp.from(now));
		llmEnabledCache.set(new CachedConfigFlag(enabled, now.plus(properties.limits().configCacheTtl())));
	}

	@Transactional
	public SessionState loadOrCreateSession(UUID requestedSessionId, UUID ownerUserId, String accountType) {
		Instant now = clock.instant();
		Instant expiresAt = now.plus(properties.limits().sessionTtl());
		if (requestedSessionId == null) {
			UUID newId = UUID.randomUUID();
			jdbc.update("""
					INSERT INTO chat_sessions (session_id, owner_user_id, account_type, shown_product_ids, created_at, updated_at, expires_at)
					VALUES (?, ?, ?, '[]', ?, ?, ?)
					""", newId, ownerUserId, accountType, Timestamp.from(now), Timestamp.from(now), Timestamp.from(expiresAt));
			return new SessionState(newId, ownerUserId, accountType, List.of(), expiresAt, List.of());
		}

		SessionState existing = findOwnedSession(requestedSessionId, ownerUserId, now);
		if (existing == null) {
			throw new ApiException(ErrorCode.NOT_FOUND, "Chat session not found");
		}
		return existing;
	}

	public SessionState getSession(UUID sessionId, UUID ownerUserId) {
		SessionState existing = findOwnedSession(sessionId, ownerUserId, clock.instant());
		if (existing == null) {
			throw new ApiException(ErrorCode.NOT_FOUND, "Chat session not found");
		}
		return existing;
	}

	@Transactional
	public void deleteSession(UUID sessionId, UUID ownerUserId) {
		int deleted = jdbc.update(
				"DELETE FROM chat_sessions WHERE session_id = ? AND owner_user_id = ?",
				sessionId, ownerUserId);
		if (deleted == 0) {
			throw new ApiException(ErrorCode.NOT_FOUND, "Chat session not found");
		}
	}

	@Transactional
	public void appendTurnPair(
			UUID sessionId,
			UUID ownerUserId,
			String userMessage,
			String assistantMessage,
			String tier,
			boolean fallback,
			List<UUID> updatedShownProductIds) {
		Instant now = clock.instant();
		Instant newExpiry = now.plus(properties.limits().sessionTtl());
		Integer maxIndex = jdbc.queryForObject(
				"SELECT COALESCE(MAX(turn_index), 0) FROM chat_turns WHERE session_id = ?",
				Integer.class, sessionId);
		int nextIdx = (maxIndex == null ? 0 : maxIndex) + 1;
		int maxTurnChars = properties.limits().maxTurnChars();

		jdbc.update("""
				INSERT INTO chat_turns (turn_id, session_id, turn_index, role, content, tier, fallback, created_at)
				VALUES (?, ?, ?, 'USER', ?, NULL, FALSE, ?)
				""", UUID.randomUUID(), sessionId, nextIdx, truncate(userMessage, maxTurnChars), Timestamp.from(now));

		jdbc.update("""
				INSERT INTO chat_turns (turn_id, session_id, turn_index, role, content, tier, fallback, created_at)
				VALUES (?, ?, ?, 'ASSISTANT', ?, ?, ?, ?)
				""", UUID.randomUUID(), sessionId, nextIdx + 1, truncate(assistantMessage, maxTurnChars), tier, fallback, Timestamp.from(now));

		List<UUID> cappedShown = updatedShownProductIds == null ? List.of()
				: updatedShownProductIds.stream().distinct().limit(properties.limits().maxShownProductIds()).toList();
		String shownJson = writeUuids(cappedShown);
		jdbc.update("""
				UPDATE chat_sessions
				SET shown_product_ids = ?, updated_at = ?, expires_at = ?
				WHERE session_id = ? AND owner_user_id = ?
				""", shownJson, Timestamp.from(now), Timestamp.from(newExpiry), sessionId, ownerUserId);

		int keepMessages = Math.max(2, properties.limits().maxHistoryTurns() * 2);
		jdbc.update("""
				DELETE FROM chat_turns
				WHERE session_id = ?
				  AND turn_id NOT IN (
				      SELECT turn_id FROM chat_turns WHERE session_id = ? ORDER BY turn_index DESC LIMIT ?
				  )
				""", sessionId, sessionId, keepMessages);
	}

	private SessionState findOwnedSession(UUID sessionId, UUID ownerUserId, Instant now) {
		List<SessionRow> rows = jdbc.query("""
				SELECT session_id, owner_user_id, account_type, shown_product_ids, expires_at
				FROM chat_sessions
				WHERE session_id = ? AND owner_user_id = ? AND expires_at > ?
				""", (rs, rowNum) -> new SessionRow(
				UUID.fromString(rs.getString("session_id")),
				UUID.fromString(rs.getString("owner_user_id")),
				rs.getString("account_type"),
				rs.getString("shown_product_ids"),
				rs.getTimestamp("expires_at").toInstant()),
				sessionId, ownerUserId, Timestamp.from(now));
		if (rows.isEmpty()) {
			return null;
		}
		SessionRow row = rows.getFirst();
		int maxMessages = Math.max(2, properties.limits().maxHistoryTurns() * 2);
		List<TurnView> turnsDesc = jdbc.query("""
				SELECT role, content, tier, fallback, created_at
				FROM chat_turns
				WHERE session_id = ?
				ORDER BY turn_index DESC
				LIMIT ?
				""", (rs, rowNum) -> new TurnView(
				rs.getString("role"),
				rs.getString("content"),
				rs.getString("tier"),
				rs.getBoolean("fallback"),
				rs.getTimestamp("created_at").toInstant()),
				sessionId, maxMessages);
		List<TurnView> chronological = new ArrayList<>(turnsDesc);
		Collections.reverse(chronological);
		return new SessionState(
				row.sessionId(),
				row.ownerUserId(),
				row.accountType(),
				readUuids(row.shownProductIdsJson()),
				row.expiresAt(),
				List.copyOf(chronological));
	}

	private List<UUID> readUuids(String raw) {
		if (raw == null || raw.isBlank()) {
			return List.of();
		}
		try {
			return json.readValue(raw, new TypeReference<>() {});
		}
		catch (RuntimeException ex) {
			return List.of();
		}
	}

	private String writeUuids(List<UUID> ids) {
		try {
			return json.writeValueAsString(ids);
		}
		catch (RuntimeException ex) {
			return "[]";
		}
	}

	private static String truncate(String text, int maxChars) {
		if (text == null) {
			return "";
		}
		return text.length() <= maxChars ? text : text.substring(0, maxChars);
	}

	public record SessionState(
			UUID sessionId,
			UUID ownerUserId,
			String accountType,
			List<UUID> shownProductIds,
			Instant expiresAt,
			List<TurnView> turns) {}

	private record SessionRow(
			UUID sessionId,
			UUID ownerUserId,
			String accountType,
			String shownProductIdsJson,
			Instant expiresAt) {}

	private record CachedConfigFlag(boolean enabled, Instant expiresAt) {}
}
