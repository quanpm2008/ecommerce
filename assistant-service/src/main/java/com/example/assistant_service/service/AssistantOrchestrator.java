package com.example.assistant_service.service;

import com.example.assistant_service.client.ProductCatalogClient;
import com.example.assistant_service.client.ProductCatalogClient.CategorySummary;
import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.client.ProductCatalogClient.ProductDetail;
import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import com.example.assistant_service.common.web.ApiResponse.PageMeta;
import com.example.assistant_service.config.AssistantMetrics;
import com.example.assistant_service.config.AssistantProperties;
import com.example.assistant_service.dto.AssistantDtos.ChatRequest;
import com.example.assistant_service.dto.AssistantDtos.ChatResponse;
import com.example.assistant_service.dto.AssistantDtos.PolicyCitation;
import com.example.assistant_service.dto.AssistantDtos.SessionDetailResponse;
import com.example.assistant_service.dto.AssistantDtos.SessionSummaryResponse;
import com.example.assistant_service.dto.AssistantDtos.TurnView;
import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import com.example.assistant_service.knowledge.PolicyBm25Index;
import com.example.assistant_service.knowledge.PolicyBm25Index.ScoredChunk;
import com.example.assistant_service.knowledge.VietnameseText;
import com.example.assistant_service.llm.AssistantLlmClient;
import com.example.assistant_service.llm.AssistantLlmClient.LlmRequest;
import com.example.assistant_service.llm.AssistantLlmClient.LlmResult;
import com.example.assistant_service.repository.AssistantStore;
import com.example.assistant_service.repository.AssistantStore.SessionState;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.PostCheckValidator.ValidationOutcome;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AssistantOrchestrator {

	private static final Logger log = LoggerFactory.getLogger(AssistantOrchestrator.class);

	private final AssistantProperties properties;
	private final AssistantStore store;
	private final ProductCatalogClient catalogClient;
	private final PolicyBm25Index bm25Index;
	private final Tier0Guard tier0;
	private final Tier1FaqMatcher tier1;
	private final Tier2RuleParser tier2;
	private final AssistantLlmClient llmClient;
	private final PostCheckValidator postCheck;
	private final AssistantMetrics metrics;
	private final ExecutorService virtualExecutor;
	private final Semaphore llmBulkhead;

	public AssistantOrchestrator(
			AssistantProperties properties,
			AssistantStore store,
			ProductCatalogClient catalogClient,
			PolicyBm25Index bm25Index,
			Tier0Guard tier0,
			Tier1FaqMatcher tier1,
			Tier2RuleParser tier2,
			AssistantLlmClient llmClient,
			PostCheckValidator postCheck,
			AssistantMetrics metrics,
			ExecutorService virtualExecutor) {
		this.properties = properties;
		this.store = store;
		this.catalogClient = catalogClient;
		this.bm25Index = bm25Index;
		this.tier0 = tier0;
		this.tier1 = tier1;
		this.tier2 = tier2;
		this.llmClient = llmClient;
		this.postCheck = postCheck;
		this.metrics = metrics;
		this.virtualExecutor = virtualExecutor;
		this.llmBulkhead = new Semaphore(Math.max(1, properties.llm().maxConcurrent()));
	}

	public ChatResponse chat(AssistantPrincipal principal, ChatRequest request, String requestId) {
		long startNanos = System.nanoTime();
		String message = request.message() == null ? "" : request.message().strip();
		if (message.isEmpty() || message.length() > properties.limits().maxMessageChars()) {
			throw ApiException.forField(ErrorCode.VALIDATION_ERROR, "message", "INVALID_LENGTH",
					"Tin nhắn không được rỗng và tối đa " + properties.limits().maxMessageChars() + " ký tự.");
		}

		if (!store.tryConsumeRateLimit(principal.userId(), properties.limits().ratePerMinute())) {
			throw new ApiException(ErrorCode.RATE_LIMITED);
		}

		SessionState session = store.loadOrCreateSession(request.sessionId(), principal.userId(), principal.accountType());
		Set<String> allowedAudiences = principal.isSeller() ? Set.of("PUBLIC", "SELLER") : Set.of("PUBLIC");

		// Tier 0: deterministic guardrails
		Optional<Tier0Guard.GuardResult> t0 = tier0.evaluate(message);
		if (t0.isPresent()) {
			return finishTurn(session, message, t0.get().reply(), "TIER_0_BLOCKED",
					false, null, List.of(), List.of(), startNanos);
		}

		// Tier 1: deterministic policy FAQ
		Optional<Tier1FaqMatcher.MatchResult> t1 = tier1.match(message, allowedAudiences);
		if (t1.isPresent()) {
			return finishTurn(session, message, t1.get().answer(), "TIER_1_POLICY",
					false, null, List.of(), List.of(t1.get().citation()), startNanos);
		}

		// Load dynamic catalog categories (cached 60s; fallback gracefully if catalog unreachable on pure policy question)
		List<CategorySummary> categories = List.of();
		boolean catalogError = false;
		try {
			categories = catalogClient.categories(principal.bearerToken(), requestId);
		}
		catch (ApiException ex) {
			catalogError = true;
		}

		ParsedQuery parsed = tier2.parse(message, categories);

		// Tier 2: direct deterministic product search
		if (!parsed.requiresTier3() && parsed.hasShoppingIntent()) {
			if (catalogError) {
				metrics.recordFallback("CATALOG_ERROR");
				return finishTurn(session, message,
						"Hệ thống tìm kiếm sản phẩm đang tạm gián đoạn, bạn vui lòng thử lại sau ít phút hoặc tìm trực tiếp trên thanh tìm kiếm.",
						"TIER_2_RULE", true, "CATALOG_ERROR", List.of(), List.of(), startNanos);
			}
			try {
				if (Tier2RuleParser.isShopOnlyRequest(parsed)) {
					return finishTurn(session, message,
							"Hiện công cụ tìm kiếm công khai chưa hỗ trợ tìm kiếm hoặc xếp hạng danh sách cửa hàng (shop); bạn có thể tìm sản phẩm cụ thể để xem thông tin và đánh giá của từng shop bán.",
							"TIER_2_RULE", false, null, List.of(), List.of(), startNanos);
				}
				if (Tier2RuleParser.isBestsellerOnlyRequest(message, parsed)) {
					List<ProductCard> topRated = searchTier2WithSort(parsed, "ratingAverage,desc", principal.bearerToken(), requestId);
					if (topRated.isEmpty()) {
						return finishTurn(session, message,
								"Hiện công cụ tìm kiếm công khai chưa hỗ trợ xếp hạng theo lượt bán chạy và chưa có sản phẩm phù hợp điều kiện bạn chọn.",
								"TIER_2_RULE", false, null, List.of(), List.of(), startNanos);
					}
					String reply = "Hiện công cụ tìm kiếm công khai chưa hỗ trợ xếp hạng theo số lượng bán chạy; bạn có thể tham khảo "
							+ topRated.size() + " sản phẩm có đánh giá cao nhất đang còn hàng:";
					return finishTurn(session, message, reply, "TIER_2_RULE",
							false, null, topRated, List.of(), startNanos);
				}
				List<ProductCard> inStock = searchTier2WithRelaxation(parsed, principal.bearerToken(), requestId);
				if (inStock.isEmpty()) {
					String emptyReply = buildEmptySearchReply(parsed);
					return finishTurn(session, message, emptyReply, "TIER_2_RULE",
							false, null, List.of(), List.of(), startNanos);
				}
				String okReply = buildTier2Reply(parsed, inStock);
				return finishTurn(session, message, okReply, "TIER_2_RULE",
						false, null, inStock, List.of(), startNanos);
			}
			catch (ApiException ex) {
				metrics.recordFallback("CATALOG_ERROR");
				return finishTurn(session, message,
						"Không thể truy vấn danh mục sản phẩm lúc này, bạn vui lòng thử lại sau ít phút.",
						"TIER_2_RULE", true, "CATALOG_ERROR", List.of(), List.of(), startNanos);
			}
		}

		// Tier 3: Gemini Flash Lite
		if (!store.isLlmEnabled()) {
			metrics.recordFallback("LLM_DISABLED");
			return finishTurn(session, message,
					"Trợ lý AI hiện đang tạm tắt để bảo trì. Bạn vẫn có thể tìm sản phẩm theo cú pháp như \"laptop dưới 20 triệu\" hoặc hỏi ngắn gọn về chính sách.",
					"TIER_3_LLM", true, "LLM_DISABLED", List.of(), List.of(), startNanos);
		}

		if (!llmBulkhead.tryAcquire()) {
			metrics.recordFallback("BUSY_503");
			metrics.recordRequest("TIER_3_LLM", System.nanoTime() - startNanos);
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "Trợ lý AI đang bận, vui lòng thử lại sau giây lát.");
		}

		try {
			if (!store.tryConsumeDailyLlmQuota(principal.userId(), properties.limits().dailyLlmQuota())) {
				metrics.recordFallback("QUOTA_EXCEEDED");
				return finishTurn(session, message,
						"Bạn đã dùng hết lượt hỏi AI nâng cao trong ngày hôm nay. Bạn vẫn có thể tìm kiếm sản phẩm trực tiếp hoặc hỏi các câu chính sách cơ bản.",
						"TIER_3_LLM", true, "QUOTA_EXCEEDED", List.of(), List.of(), startNanos);
			}

			return executeTier3(principal, request, session, message, categories, parsed, allowedAudiences, requestId, startNanos);
		}
		finally {
			llmBulkhead.release();
		}
	}

	public SessionPageResult listSessions(AssistantPrincipal principal, int page, int size) {
		if (page < 1) {
			throw ApiException.forField(ErrorCode.VALIDATION_ERROR, "page", "INVALID_PAGE", "page must be >= 1");
		}
		if (size < 1 || size > 100) {
			throw ApiException.forField(ErrorCode.VALIDATION_ERROR, "size", "INVALID_SIZE", "size must be between 1 and 100");
		}
		AssistantStore.SessionPage result = store.listSessions(principal.userId(), principal.accountType(), page, size);
		int totalPages = result.totalItems() == 0L ? 0 : (int) Math.ceil((double) result.totalItems() / size);
		return new SessionPageResult(result.items(), new PageMeta(page, size, result.totalItems(), totalPages));
	}

	public SessionDetailResponse getSession(AssistantPrincipal principal, UUID sessionId) {
		SessionState state = store.getSession(sessionId, principal.userId());
		return new SessionDetailResponse(
				state.sessionId(), state.title(), state.accountType(), state.shownProductIds(),
				state.createdAt(), state.updatedAt(), state.expiresAt(), state.turns());
	}

	public void deleteSession(AssistantPrincipal principal, UUID sessionId) {
		store.deleteSession(sessionId, principal.userId());
	}

	public record SessionPageResult(List<SessionSummaryResponse> items, PageMeta meta) {}

	private ChatResponse executeTier3(
			AssistantPrincipal principal,
			ChatRequest request,
			SessionState session,
			String message,
			List<CategorySummary> categories,
			ParsedQuery parsed,
			Set<String> allowedAudiences,
			String requestId,
			long startNanos) {

		long deadlineNanos = System.nanoTime() + properties.llm().turnTimeoutMs() * 1_000_000L;

		// Pre-fetch verified shown products and catalog candidates concurrently on Virtual Threads
		CompletableFuture<List<ProductCard>> shownFuture = CompletableFuture.supplyAsync(
				() -> resolveShownProducts(principal, session, request.shownProductIds(), requestId),
				virtualExecutor);
		CompletableFuture<List<ProductCard>> prefetchFuture = parsed.hasShoppingIntent()
				? CompletableFuture.supplyAsync(() -> {
					try {
						return searchTier2WithRelaxation(parsed, principal.bearerToken(), requestId);
					}
					catch (RuntimeException ignored) {
						return List.of();
					}
				}, virtualExecutor)
				: CompletableFuture.completedFuture(List.of());

		List<ProductCard> shownContext = shownFuture.join();
		List<ProductCard> prefetchedProducts = prefetchFuture.join();
		List<PolicyChunk> prefetchedPolicies = bm25Index.search(message, allowedAudiences, 3).stream()
				.map(ScoredChunk::chunk)
				.toList();

		// Redact PII and keep only recent context window turns before invoking Gemini (NFR-AST-003)
		String redactedMessage = VietnameseText.redactPii(message);
		int maxContextMessages = Math.max(2, properties.limits().maxHistoryTurns() * 2);
		int maxTurnChars = properties.limits().maxTurnChars();
		List<TurnView> recentTurns = sliceRecentTurns(session.turns(), maxContextMessages);
		List<TurnView> redactedHistory = recentTurns.stream()
				.map(t -> new TurnView(
						t.role(),
						truncateTurn(VietnameseText.redactPii(t.content()), maxTurnChars),
						t.tier(),
						t.fallback(),
						t.fallbackReason(),
						List.of(),
						List.of(),
						t.createdAt()))
				.toList();

		LlmRequest llmReq = new LlmRequest(
				principal, requestId, redactedMessage, redactedHistory, shownContext,
				categories, parsed, prefetchedProducts, prefetchedPolicies,
				allowedAudiences, deadlineNanos, null);
		LlmResult llmResult = llmClient.generateAnswer(llmReq);
		metrics.recordLlmTokens(llmResult.inputTokens(), llmResult.outputTokens());

		ValidationOutcome validated = postCheck.validate(llmResult, parsed);

		// Optional 1 corrective retry if policy audit failed and > 2.5s budget remains
		if (!validated.passed() && validated.needsRetry()
				&& (deadlineNanos - System.nanoTime()) > 2_500_000_000L) {
			LlmRequest retryReq = new LlmRequest(
					principal, requestId, redactedMessage, redactedHistory, shownContext,
					categories, parsed, prefetchedProducts, prefetchedPolicies,
					allowedAudiences, deadlineNanos, validated.retryFeedback());
			LlmResult retryResult = llmClient.generateAnswer(retryReq);
			metrics.recordLlmTokens(retryResult.inputTokens(), retryResult.outputTokens());
			llmResult = retryResult;
			validated = postCheck.validate(retryResult, parsed);
		}

		if (validated.passed()) {
			return finishTurn(session, message, validated.sanitizedText(), "TIER_3_LLM",
					false, null, validated.products(), validated.citations(), startNanos);
		}

		// Grounded fallback if policy retry still failed but we have retrieved policy chunks
		if (!llmResult.seenPoliciesById().isEmpty() && "POSTCHECK_REJECTED".equals(validated.failureReason())) {
			PolicyChunk top = llmResult.seenPoliciesById().values().iterator().next();
			List<PolicyCitation> cites = List.of(new PolicyCitation(top.policyId(), top.sectionTitle(), top.url()));
			metrics.recordFallback("POSTCHECK_REJECTED");
			String safePolicyText = "**" + top.sectionTitle() + "**\n" + top.body();
			return finishTurn(session, message, safePolicyText, "TIER_3_LLM",
					true, "POSTCHECK_REJECTED", List.of(), cites, startNanos);
		}

		String reason = validated.failureReason() == null ? "LLM_ERROR" : validated.failureReason();
		metrics.recordFallback(reason);
		return finishTurn(session, message,
				"Xin lỗi, trợ lý AI chưa thể xử lý trọn vẹn yêu cầu lúc này. Bạn có thể thử diễn đạt ngắn hơn hoặc dùng thanh tìm kiếm sản phẩm trực tiếp.",
				"TIER_3_LLM", true, reason, List.of(), List.of(), startNanos);
	}

	private List<ProductCard> searchTier2WithRelaxation(ParsedQuery parsed, String bearerToken, String requestId) {
		return searchTier2WithSort(parsed, parsed.sort(), bearerToken, requestId);
	}

	private List<ProductCard> searchTier2WithSort(
			ParsedQuery parsed, String sort, String bearerToken, String requestId) {
		List<ProductCard> primary = filterValidStock(catalogClient.searchProducts(
				parsed.query(), parsed.categoryId(), null,
				parsed.minPriceVnd(), parsed.maxPriceVnd(), 8, sort,
				bearerToken, requestId), parsed);
		if (!primary.isEmpty()) {
			return primary;
		}
		if (parsed.categoryId() != null && parsed.query() != null && !parsed.query().isBlank()) {
			List<ProductCard> withoutCategory = filterValidStock(catalogClient.searchProducts(
					parsed.query(), null, null,
					parsed.minPriceVnd(), parsed.maxPriceVnd(), 8, sort,
					bearerToken, requestId), parsed);
			if (!withoutCategory.isEmpty()) {
				return withoutCategory;
			}
		}
		String relaxed = Tier2RuleParser.relaxQuery(parsed.query());
		if (relaxed != null) {
			return filterValidStock(catalogClient.searchProducts(
					relaxed, null, null,
					parsed.minPriceVnd(), parsed.maxPriceVnd(), 8, sort,
					bearerToken, requestId), parsed);
		}
		return List.of();
	}

	private static List<ProductCard> filterValidStock(List<ProductCard> raw, ParsedQuery parsed) {
		return raw.stream()
				.filter(ProductCard::isInStock)
				.filter(card -> !PostCheckValidator.violatesPrice(card, parsed))
				.limit(5)
				.toList();
	}

	private List<ProductCard> resolveShownProducts(
			AssistantPrincipal principal, SessionState session, List<UUID> requestedIds, String requestId) {
		Set<UUID> candidates = new LinkedHashSet<>();
		if (requestedIds != null) {
			for (UUID id : requestedIds) {
				if (id != null && session.shownProductIds().contains(id) && candidates.size() < 4) {
					candidates.add(id);
				}
			}
		}
		for (UUID id : session.shownProductIds()) {
			if (candidates.size() >= 4) {
				break;
			}
			if (id != null) {
				candidates.add(id);
			}
		}
		if (candidates.isEmpty()) {
			return List.of();
		}

		List<CompletableFuture<ProductDetail>> futures = candidates.stream()
				.map(id -> CompletableFuture.supplyAsync(
						() -> catalogClient.getProductDetail(id, principal.bearerToken(), requestId),
						virtualExecutor))
				.toList();

		List<ProductCard> out = new ArrayList<>(futures.size());
		for (CompletableFuture<ProductDetail> future : futures) {
			ProductDetail detail = future.join();
			if (detail != null) {
				out.add(detail.toCard());
			}
		}
		return out;
	}

	private ChatResponse finishTurn(
			SessionState session,
			String userMessage,
			String answer,
			String tier,
			boolean fallback,
			String fallbackReason,
			List<ProductCard> products,
			List<PolicyCitation> citations,
			long startNanos) {
		List<UUID> updatedShown = products.isEmpty()
				? session.shownProductIds()
				: products.stream().map(ProductCard::productId).toList();
		store.appendTurnPair(
				session.sessionId(), session.ownerUserId(),
				userMessage, answer, tier, fallback, fallbackReason,
				products, citations, updatedShown);
		long elapsedNanos = System.nanoTime() - startNanos;
		metrics.recordRequest(tier, elapsedNanos);
		log.info("assistant.turn tier={} fallback={} reason={} products={} citations={} ms={}",
				tier, fallback, fallbackReason == null ? "-" : fallbackReason,
				products.size(), citations.size(), Math.round(elapsedNanos / 1_000_000.0));
		return new ChatResponse(session.sessionId(), tier, fallback, fallbackReason, answer, products, citations);
	}

	private static List<TurnView> sliceRecentTurns(List<TurnView> turns, int maxMessages) {
		if (turns == null || turns.size() <= maxMessages) {
			return turns == null ? List.of() : turns;
		}
		return turns.subList(turns.size() - maxMessages, turns.size());
	}

	private static String truncateTurn(String text, int maxChars) {
		if (text == null || maxChars <= 0 || text.length() <= maxChars) {
			return text == null ? "" : text;
		}
		return text.substring(0, maxChars);
	}

	private static String buildEmptySearchReply(ParsedQuery parsed) {
		StringBuilder sb = new StringBuilder("Hiện chưa tìm thấy sản phẩm còn hàng khớp đúng điều kiện");
		if (parsed.query() != null && !parsed.query().isBlank()) {
			sb.append(" \"").append(parsed.query()).append('"');
		}
		if (parsed.maxPriceVnd() != null) {
			sb.append(" dưới ").append(String.format("%,d", parsed.maxPriceVnd()).replace(',', '.')).append("đ");
		}
		sb.append(". Bạn có thể thử nới khoảng giá hoặc bỏ bớt từ khóa chi tiết để xem nhiều lựa chọn hơn.");
		return sb.toString();
	}

	private static String buildTier2Reply(ParsedQuery parsed, List<ProductCard> inStock) {
		StringBuilder sb = new StringBuilder("Tìm thấy ").append(inStock.size()).append(" sản phẩm");
		if ("ratingAverage,desc".equals(parsed.sort())) {
			sb.append(" có đánh giá cao nhất");
		}
		sb.append(" phù hợp");
		if (parsed.maxPriceVnd() != null) {
			sb.append(" dưới ").append(String.format("%,d", parsed.maxPriceVnd()).replace(',', '.')).append("đ");
		}
		sb.append(':');
		return sb.toString();
	}
}
