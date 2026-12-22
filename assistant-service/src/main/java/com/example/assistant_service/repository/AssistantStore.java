package com.example.assistant_service.repository;

import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import com.example.assistant_service.config.AssistantProperties;
import com.example.assistant_service.dto.AssistantDtos.PolicyCitation;
import com.example.assistant_service.dto.AssistantDtos.SessionSummaryResponse;
import com.example.assistant_service.dto.AssistantDtos.TurnView;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class AssistantStore {

	private static final ZoneId GMT_PLUS_7 = ZoneId.of("Asia/Ho_Chi_Minh");

	private static final int MAX_TITLE_CHARS = 80;
	private static final int MAX_PREVIEW_CHARS = 120;
	private static final int MAX_STORED_CHAR_PER_TURN = 8000;
	private static final TypeReference<List<UUID>> UUID_LIST_TYPE = new TypeReference<>() {};
	private static final TypeReference<List<ProductCard>> PRODUCT_LIST_TYPE = new TypeReference<>() {};
	private static final TypeReference<List<PolicyCitation>> CITATION_LIST_TYPE = new TypeReference<>() {};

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
		if (requestedSessionId == null) {
			evictExcessSessions(ownerUserId);
			UUID newId = UUID.randomUUID();
			Instant expiresAt = resolveExpiry(now);
			jdbc.update("""
					INSERT INTO chat_sessions (session_id, owner_user_id, account_type, shown_product_ids, created_at, updated_at, expires_at)
					VALUES (?, ?, ?, '[]', ?, ?, ?)
					""",
					newId, ownerUserId, accountType,
					Timestamp.from(now), Timestamp.from(now), nullableTimestamp(expiresAt));
			return new SessionState(newId, ownerUserId, null, accountType, List.of(), now, now, expiresAt, List.of());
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

	public SessionPage listSessions(UUID ownerUserId, String accountType, int page, int size) {
		Instant now = clock.instant();
		SqlParameterValue nowParam = new SqlParameterValue(Types.TIMESTAMP, Timestamp.from(now));
		Long totalObj = jdbc.queryForObject("""
				SELECT COUNT(*)
				FROM chat_sessions s
				WHERE s.owner_user_id = ?
				  AND s.account_type = ?
				  AND (s.expires_at IS NULL OR s.expires_at > ?)
				  AND EXISTS (SELECT 1 FROM chat_turns t WHERE t.session_id = s.session_id)
				""", Long.class, ownerUserId, accountType, nowParam);
		long totalItems = totalObj == null ? 0L : totalObj;
		if (totalItems == 0L) {
			return new SessionPage(List.of(), 0L);
		}

		int offset = (page - 1) * size;
		List<SessionSummaryResponse> items = jdbc.query("""
				SELECT s.session_id,
				       s.title,
				       s.account_type,
				       s.created_at,
				       s.updated_at,
				       s.expires_at,
				       COALESCE((SELECT COUNT(*) FROM chat_turns t WHERE t.session_id = s.session_id AND t.role = 'USER'), 0) AS turn_count,
				       (SELECT t.content FROM chat_turns t WHERE t.session_id = s.session_id ORDER BY t.turn_index DESC LIMIT 1) AS last_content
				FROM chat_sessions s
				WHERE s.owner_user_id = ?
				  AND s.account_type = ?
				  AND (s.expires_at IS NULL OR s.expires_at > ?)
				  AND EXISTS (SELECT 1 FROM chat_turns t WHERE t.session_id = s.session_id)
				ORDER BY s.updated_at DESC
				LIMIT ? OFFSET ?
				""",
				(rs, rowNum) -> {
					Timestamp exp = rs.getTimestamp("expires_at");
					return new SessionSummaryResponse(
							UUID.fromString(rs.getString("session_id")),
							rs.getString("title"),
							rs.getString("account_type"),
							summarizeText(rs.getString("last_content"), MAX_PREVIEW_CHARS),
							rs.getInt("turn_count"),
							rs.getTimestamp("created_at").toInstant(),
							rs.getTimestamp("updated_at").toInstant(),
							exp == null ? null : exp.toInstant());
				},
				ownerUserId, accountType, nowParam, size, offset);
		return new SessionPage(List.copyOf(items), totalItems);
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
	public CleanupStats cleanupStaleState(
			Duration rateLimitRetention,
			int quotaRetentionDays,
			Duration emptySessionGrace) {
		Instant now = clock.instant();
		Duration safeRateRetention = (rateLimitRetention == null || rateLimitRetention.isNegative() || rateLimitRetention.isZero())
				? Duration.ofHours(2)
				: rateLimitRetention;
		int safeQuotaDays = Math.max(1, quotaRetentionDays);
		Duration safeEmptyGrace = (emptySessionGrace == null || emptySessionGrace.isNegative() || emptySessionGrace.isZero())
				? Duration.ofHours(1)
				: emptySessionGrace;

		long rateCutoffMinute = now.minus(safeRateRetention).getEpochSecond() / 60L;
		int deletedRateBuckets = jdbc.update(
				"DELETE FROM user_rate_limit_buckets WHERE window_minute < ?",
				rateCutoffMinute);

		LocalDate quotaCutoffDate = LocalDate.now(clock.withZone(GMT_PLUS_7)).minusDays(safeQuotaDays);
		int deletedDailyQuotas = jdbc.update(
				"DELETE FROM assistant_daily_quota WHERE usage_date < ?",
				Date.valueOf(quotaCutoffDate));

		int deletedExpiredSessions = jdbc.update(
				"DELETE FROM chat_sessions WHERE expires_at IS NOT NULL AND expires_at < ?",
				Timestamp.from(now));

		int deletedEmptySessions = jdbc.update("""
				DELETE FROM chat_sessions s
				WHERE s.updated_at < ?
				  AND NOT EXISTS (SELECT 1 FROM chat_turns t WHERE t.session_id = s.session_id)
				""", Timestamp.from(now.minus(safeEmptyGrace)));

		return new CleanupStats(
				deletedRateBuckets,
				deletedDailyQuotas,
				deletedExpiredSessions,
				deletedEmptySessions);
	}

	@Transactional
	public void appendTurnPair(
			UUID sessionId,
			UUID ownerUserId,
			String userMessage,
			String assistantMessage,
			String tier,
			boolean fallback,
			String fallbackReason,
			List<ProductCard> products,
			List<PolicyCitation> citations,
			List<UUID> updatedShownProductIds) {
		Instant now = clock.instant();
		Instant newExpiry = resolveExpiry(now);
		List<Integer> locked = jdbc.query(
				"SELECT 1 FROM chat_sessions WHERE session_id = ? AND owner_user_id = ? FOR UPDATE",
				(rs, rowNum) -> rs.getInt(1),
				sessionId, ownerUserId);
		if (locked.isEmpty()) {
			throw new ApiException(ErrorCode.NOT_FOUND, "Chat session not found");
		}
		Integer maxIndex = jdbc.queryForObject(
				"SELECT COALESCE(MAX(turn_index), 0) FROM chat_turns WHERE session_id = ?",
				Integer.class, sessionId);
		int nextIdx = (maxIndex == null ? 0 : maxIndex) + 1;
		String productsJson = writeJson(products == null ? List.of() : products);
		String citationsJson = writeJson(citations == null ? List.of() : citations);

		jdbc.update("""
				INSERT INTO chat_turns (turn_id, session_id, turn_index, role, content, tier, fallback, fallback_reason, products_json, citations_json, created_at)
				VALUES (?, ?, ?, 'USER', ?, NULL, FALSE, NULL, '[]', '[]', ?)
				""", UUID.randomUUID(), sessionId, nextIdx, truncate(userMessage, MAX_STORED_CHAR_PER_TURN), Timestamp.from(now));

		jdbc.update("""
				INSERT INTO chat_turns (turn_id, session_id, turn_index, role, content, tier, fallback, fallback_reason, products_json, citations_json, created_at)
				VALUES (?, ?, ?, 'ASSISTANT', ?, ?, ?, ?, ?, ?, ?)
				""", UUID.randomUUID(), sessionId, nextIdx + 1, truncate(assistantMessage, MAX_STORED_CHAR_PER_TURN),
				tier, fallback, fallbackReason, productsJson, citationsJson, Timestamp.from(now));

		List<UUID> cappedShown = updatedShownProductIds == null ? List.of()
				: updatedShownProductIds.stream().distinct().limit(properties.limits().maxShownProductIds()).toList();
		String shownJson = writeJson(cappedShown);
		String derivedTitle = summarizeText(userMessage, MAX_TITLE_CHARS);
		jdbc.update("""
				UPDATE chat_sessions
				SET title = COALESCE(NULLIF(title, ''), ?),
				    shown_product_ids = ?,
				    updated_at = ?,
				    expires_at = ?
				WHERE session_id = ? AND owner_user_id = ?
				""", derivedTitle, shownJson, Timestamp.from(now), nullableTimestamp(newExpiry), sessionId, ownerUserId);

		int keepMessages = Math.max(2, properties.limits().maxStoredMessagesPerSession());
		jdbc.update("""
				DELETE FROM chat_turns
				WHERE session_id = ?
				  AND turn_id NOT IN (
				      SELECT turn_id FROM chat_turns WHERE session_id = ? ORDER BY turn_index DESC LIMIT ?
				  )
				""", sessionId, sessionId, keepMessages);
	}

	private void evictExcessSessions(UUID ownerUserId) {
		int maxSessions = properties.limits().maxSessionsPerUser();
		if (maxSessions <= 0) {
			return;
		}
		jdbc.update("""
				DELETE FROM chat_sessions
				WHERE owner_user_id = ?
				  AND session_id NOT IN (
				      SELECT session_id FROM chat_sessions
				      WHERE owner_user_id = ?
				      ORDER BY updated_at DESC
				      LIMIT ?
				  )
				""", ownerUserId, ownerUserId, Math.max(0, maxSessions - 1));
	}

	private Instant resolveExpiry(Instant now) {
		Duration ttl = properties.limits().sessionTtl();
		if (ttl == null || ttl.isZero() || ttl.isNegative()) {
			return null;
		}
		return now.plus(ttl);
	}

	private static SqlParameterValue nullableTimestamp(Instant instant) {
		return new SqlParameterValue(Types.TIMESTAMP, instant == null ? null : Timestamp.from(instant));
	}

	private SessionState findOwnedSession(UUID sessionId, UUID ownerUserId, Instant now) {
		List<SessionRow> rows = jdbc.query("""
				SELECT session_id, owner_user_id, title, account_type, shown_product_ids, created_at, updated_at, expires_at
				FROM chat_sessions
				WHERE session_id = ? AND owner_user_id = ? AND (expires_at IS NULL OR expires_at > ?)
				""", (rs, rowNum) -> {
			Timestamp exp = rs.getTimestamp("expires_at");
			return new SessionRow(
					UUID.fromString(rs.getString("session_id")),
					UUID.fromString(rs.getString("owner_user_id")),
					rs.getString("title"),
					rs.getString("account_type"),
					rs.getString("shown_product_ids"),
					rs.getTimestamp("created_at").toInstant(),
					rs.getTimestamp("updated_at").toInstant(),
					exp == null ? null : exp.toInstant());
		}, sessionId, ownerUserId, Timestamp.from(now));
		if (rows.isEmpty()) {
			return null;
		}
		SessionRow row = rows.getFirst();
		int maxMessages = Math.max(2, properties.limits().maxStoredMessagesPerSession());
		List<TurnView> turnsDesc = jdbc.query("""
				SELECT role, content, tier, fallback, fallback_reason, products_json, citations_json, created_at
				FROM chat_turns
				WHERE session_id = ?
				ORDER BY turn_index DESC
				LIMIT ?
				""", (rs, rowNum) -> new TurnView(
				rs.getString("role"),
				rs.getString("content"),
				rs.getString("tier"),
				rs.getBoolean("fallback"),
				rs.getString("fallback_reason"),
				readJsonList(rs.getString("products_json"), PRODUCT_LIST_TYPE),
				readJsonList(rs.getString("citations_json"), CITATION_LIST_TYPE),
				rs.getTimestamp("created_at").toInstant()),
				sessionId, maxMessages);
		List<TurnView> chronological = new ArrayList<>(turnsDesc);
		Collections.reverse(chronological);
		return new SessionState(
				row.sessionId(),
				row.ownerUserId(),
				row.title(),
				row.accountType(),
				readJsonList(row.shownProductIdsJson(), UUID_LIST_TYPE),
				row.createdAt(),
				row.updatedAt(),
				row.expiresAt(),
				List.copyOf(chronological));
	}

	private <T> List<T> readJsonList(String raw, TypeReference<List<T>> typeRef) {
		if (raw == null || raw.isBlank()) {
			return List.of();
		}
		try {
			List<T> parsed = json.readValue(raw, typeRef);
			return parsed == null ? List.of() : List.copyOf(parsed);
		}
		catch (RuntimeException ex) {
			return List.of();
		}
	}

	private String writeJson(Object value) {
		try {
			return json.writeValueAsString(value);
		}
		catch (RuntimeException ex) {
			return "[]";
		}
	}

	private static String summarizeText(String text, int maxChars) {
		if (text == null) {
			return null;
		}
		String singleLine = text.replaceAll("\\s+", " ").trim();
		if (singleLine.isEmpty()) {
			return "";
		}
		if (singleLine.length() <= maxChars) {
			return singleLine;
		}
		return maxChars <= 3 ? singleLine.substring(0, maxChars) : singleLine.substring(0, maxChars - 3).trim() + "...";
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
			String title,
			String accountType,
			List<UUID> shownProductIds,
			Instant createdAt,
			Instant updatedAt,
			Instant expiresAt,
			List<TurnView> turns) {}

	public record SessionPage(List<SessionSummaryResponse> items, long totalItems) {}

	public record CleanupStats(
			int deletedRateLimitBuckets,
			int deletedDailyQuotas,
			int deletedExpiredSessions,
			int deletedEmptySessions) {

		public int totalDeleted() {
			return deletedRateLimitBuckets + deletedDailyQuotas + deletedExpiredSessions + deletedEmptySessions;
		}
	}

	private record SessionRow(
			UUID sessionId,
			UUID ownerUserId,
			String title,
			String accountType,
			String shownProductIdsJson,
			Instant createdAt,
			Instant updatedAt,
			Instant expiresAt) {}

	private record CachedConfigFlag(boolean enabled, Instant expiresAt) {}
}
