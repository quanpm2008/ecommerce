package com.example.assistant_service.service;

import com.example.assistant_service.client.CustomerActivityClient;
import com.example.assistant_service.client.CustomerActivityClient.ActivityItem;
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
import com.example.assistant_service.llm.AssistantLlmClient.PersonalizationContext;
import com.example.assistant_service.repository.AssistantStore;
import com.example.assistant_service.repository.AssistantStore.SessionState;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.PostCheckValidator.ValidationOutcome;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
	private final CustomerActivityClient activityClient;
	private final PolicyBm25Index bm25Index;
	private final Tier0Guard tier0;
	private final Tier0GreetingHandler greetingHandler;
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
			CustomerActivityClient activityClient,
			PolicyBm25Index bm25Index,
			Tier0Guard tier0,
			Tier0GreetingHandler greetingHandler,
			Tier1FaqMatcher tier1,
			Tier2RuleParser tier2,
			AssistantLlmClient llmClient,
			PostCheckValidator postCheck,
			AssistantMetrics metrics,
			ExecutorService virtualExecutor) {
		this.properties = properties;
		this.store = store;
		this.catalogClient = catalogClient;
		this.activityClient = activityClient;
		this.bm25Index = bm25Index;
		this.tier0 = tier0;
		this.greetingHandler = greetingHandler;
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
					false, null, List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
		}

		// Greeting & small talk (0 ms, 0 LLM cost, preserves daily quota)
		Optional<Tier0GreetingHandler.GreetingResult> greeting = greetingHandler.match(message, principal.isSeller());
		if (greeting.isPresent()) {
			return finishTurn(session, message, greeting.get().reply(), "TIER_1_GREETING",
					false, null, List.of(), List.of(), greeting.get().suggestedPrompts(), startNanos);
		}

		// Tier 1: deterministic policy FAQ
		Optional<Tier1FaqMatcher.MatchResult> t1 = tier1.match(message, allowedAudiences);
		if (t1.isPresent()) {
			return finishTurn(session, message, t1.get().answer(), "TIER_1_POLICY",
					false, null, List.of(), List.of(t1.get().citation()), List.of(), startNanos);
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
						"TIER_2_RULE", true, "CATALOG_ERROR", List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
			}
			try {
				if (Tier2RuleParser.isShopOnlyRequest(parsed)) {
					return finishTurn(session, message,
							"Hiện công cụ tìm kiếm công khai chưa hỗ trợ tìm kiếm hoặc xếp hạng danh sách cửa hàng (shop); bạn có thể tìm sản phẩm cụ thể để xem thông tin và đánh giá của từng shop bán.",
							"TIER_2_RULE", false, null, List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
				}
				if (Tier2RuleParser.isBestsellerOnlyRequest(message, parsed)) {
					int fetchSize = parsed.maxRating() != null ? 50 : 12;
					List<ProductCard> bestSellers = filterValidStock(
							catalogClient.searchProducts(
									null, parsed.categoryId(), null,
									parsed.minPriceVnd(), parsed.maxPriceVnd(), 1L, parsed.minRating(), fetchSize, "soldCount,desc",
									principal.bearerToken(), requestId),
							parsed).stream()
							.filter(c -> c.soldCount() == null || c.soldCount() > 0)
							.toList();
					if (bestSellers.isEmpty()) {
						return finishTurn(session, message,
								"Hiện chưa có sản phẩm còn hàng nào phát sinh lượt mua phù hợp điều kiện bạn chọn.",
								"TIER_2_RULE", false, null, List.of(), List.of(),
								List.of("Top 5 sản phẩm đánh giá cao nhất", "5 sản phẩm mới nhất", "Gợi ý sản phẩm phù hợp với tôi"),
								startNanos);
					}
					String ratingNote = describeRatingFilter(parsed);
					StringBuilder replySb = new StringBuilder("Tìm thấy ").append(bestSellers.size())
							.append(" sản phẩm bán chạy nhất");
					if (!ratingNote.isEmpty()) {
						replySb.append(" (").append(ratingNote).append(')');
					}
					replySb.append(" đang còn hàng");
					appendPriceClause(replySb, parsed);
					replySb.append(" (theo số lượng đã mua thực tế):");
					return finishTurn(session, message, replySb.toString(), "TIER_2_RULE",
							false, null, bestSellers, List.of(), List.of(), startNanos);
				}
				List<ProductCard> inStock = searchTier2WithRelaxation(parsed, principal.bearerToken(), requestId);
				if (inStock.isEmpty()) {
					String emptyReply = buildEmptySearchReply(parsed);
					return finishTurn(session, message, emptyReply, "TIER_2_RULE",
							false, null, List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
				}
				String okReply = buildTier2Reply(parsed, inStock);
				return finishTurn(session, message, okReply, "TIER_2_RULE",
						false, null, inStock, List.of(), List.of(), startNanos);
			}
			catch (ApiException ex) {
				metrics.recordFallback("CATALOG_ERROR");
				return finishTurn(session, message,
						"Không thể truy vấn danh mục sản phẩm lúc này, bạn vui lòng thử lại sau ít phút.",
						"TIER_2_RULE", true, "CATALOG_ERROR", List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
			}
		}

		// Tier 3: Gemini Flash Lite
		if (!store.isLlmEnabled()) {
			metrics.recordFallback("LLM_DISABLED");
			return finishTurn(session, message,
					"Trợ lý AI hiện đang tạm tắt để bảo trì. Bạn vẫn có thể tìm sản phẩm theo cú pháp như \"laptop dưới 20 triệu\" hoặc hỏi ngắn gọn về chính sách.",
					"TIER_3_LLM", true, "LLM_DISABLED", List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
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
						"TIER_3_LLM", true, "QUOTA_EXCEEDED", List.of(), List.of(), buildRecoveryPrompts(principal.isSeller()), startNanos);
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

		boolean hasPolicyCue = Tier2RuleParser.hasPolicyCue(message);
		boolean isOwnData = Tier2RuleParser.isOwnDataRequest(message);
		boolean isRecommendation = Tier2RuleParser.isRecommendationRequest(message) && !hasPolicyCue && !isOwnData;
		boolean refsPrevious = Tier2RuleParser.referencesPreviousContext(message);
		UUID currentProductId = request.currentProductId();

		// Pre-fetch current viewed product, referenced shown products, and customer personalization signals concurrently
		CompletableFuture<ProductDetail> currentProductFuture = currentProductId != null
				? CompletableFuture.supplyAsync(
						() -> catalogClient.getProductDetail(currentProductId, principal.bearerToken(), requestId),
						virtualExecutor)
				: CompletableFuture.completedFuture(null);

		boolean includeShownContext = refsPrevious || isRecommendation || currentProductId != null;
		CompletableFuture<List<ProductCard>> shownFuture = includeShownContext
				? CompletableFuture.supplyAsync(
						() -> resolveShownProducts(principal, session, request.shownProductIds(), requestId),
						virtualExecutor)
				: CompletableFuture.completedFuture(List.of());

		boolean loadPersonalization = isRecommendation && !principal.isSeller();
		CompletableFuture<List<ActivityItem>> cartFuture = loadPersonalization
				? CompletableFuture.supplyAsync(
						() -> activityClient.getCartItems(principal.bearerToken(), requestId),
						virtualExecutor)
				: CompletableFuture.completedFuture(List.of());
		CompletableFuture<List<ActivityItem>> purchasedFuture = loadPersonalization
				? CompletableFuture.supplyAsync(
						() -> activityClient.getPurchasedItems(principal.bearerToken(), requestId),
						virtualExecutor)
				: CompletableFuture.completedFuture(List.of());
		CompletableFuture<List<ProductCard>> recentlyViewedFuture = loadPersonalization
				? CompletableFuture.supplyAsync(
						() -> resolveRecentlyViewedProducts(principal, request.recentlyViewedProductIds(), requestId),
						virtualExecutor)
				: CompletableFuture.completedFuture(List.of());

		ProductDetail currentProduct = currentProductFuture.join();
		List<ProductCard> shownContext = shownFuture.join();
		PersonalizationContext personalization = new PersonalizationContext(
				cartFuture.join(), purchasedFuture.join(), recentlyViewedFuture.join());

		List<ProductCard> prefetchedProducts = (!isOwnData && (parsed.hasShoppingIntent() || isRecommendation))
				? prefetchProductsForTier3(principal, session, parsed, isRecommendation, currentProductId, personalization, requestId)
				: List.of();

		// Avoid noisy policy prefetch on pure product recommendation or live :own data turns
		List<PolicyChunk> prefetchedPolicies = ((isRecommendation || isOwnData) && !hasPolicyCue)
				? List.of()
				: bm25Index.search(message, allowedAudiences, 5, PolicyBm25Index.DEFAULT_PREFETCH_MIN_SCORE).stream()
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
				principal, requestId, redactedMessage, redactedHistory, currentProduct, shownContext,
				personalization, categories, parsed, prefetchedProducts, prefetchedPolicies,
				allowedAudiences, deadlineNanos, null);
		LlmResult llmResult = llmClient.generateAnswer(llmReq);
		metrics.recordLlmTokens(llmResult.inputTokens(), llmResult.outputTokens());

		ValidationOutcome validated = postCheck.validate(llmResult, parsed);

		// Optional 1 corrective retry if policy audit failed and > 2.5s budget remains
		if (!validated.passed() && validated.needsRetry()
				&& (deadlineNanos - System.nanoTime()) > 2_500_000_000L) {
			LlmRequest retryReq = new LlmRequest(
					principal, requestId, redactedMessage, redactedHistory, currentProduct, shownContext,
					personalization, categories, parsed, prefetchedProducts, prefetchedPolicies,
					allowedAudiences, deadlineNanos, validated.retryFeedback());
			LlmResult retryResult = llmClient.generateAnswer(retryReq);
			metrics.recordLlmTokens(retryResult.inputTokens(), retryResult.outputTokens());
			llmResult = retryResult;
			validated = postCheck.validate(retryResult, parsed);
		}

		if (validated.passed()) {
			String finalAnswer = validated.sanitizedText();
			List<ProductCard> finalProducts = validated.products();
			List<PolicyCitation> finalCitations = ((isRecommendation || llmResult.ownDataToolCalled())
					&& !hasPolicyCue && !llmResult.explicitPolicyToolCalled())
					? List.of()
					: validated.citations();
			List<String> prompts = isRecommendation ? buildRecommendationPrompts(principal.isSeller()) : List.of();

			boolean isolatedTurn = !refsPrevious && !parsed.hasShoppingIntent() && !isRecommendation
					&& !hasPolicyCue && !llmResult.explicitPolicyToolCalled() && !llmResult.ownDataToolCalled();
			if (isolatedTurn && looksLikePreviousAnswerRepeat(finalAnswer, session.turns())) {
				return finishTurn(session, message,
						buildNoAnswerReply(principal.isSeller()),
						"TIER_3_LLM", false, null, List.of(), List.of(),
						buildRecoveryPrompts(principal.isSeller()), startNanos);
			}
			if (looksLikeNoAnswerReply(finalAnswer)) {
				finalProducts = List.of();
				finalCitations = List.of();
				prompts = buildRecoveryPrompts(principal.isSeller());
			}
			else if (isRecommendation && finalProducts.isEmpty()) {
				if (!prefetchedProducts.isEmpty()) {
					finalProducts = prefetchedProducts;
				}
				else if (!llmResult.seenProductsById().isEmpty()) {
					finalProducts = filterValidStock(List.copyOf(llmResult.seenProductsById().values()), parsed);
				}
			}

			return finishTurn(session, message, finalAnswer, "TIER_3_LLM",
					false, null, finalProducts, finalCitations, prompts, startNanos);
		}

		// Grounded fallback ONLY when the turn actually involves policy intent (avoid dumping stale/irrelevant policies)
		if ((hasPolicyCue || llmResult.explicitPolicyToolCalled())
				&& !llmResult.seenPoliciesById().isEmpty()
				&& "POSTCHECK_REJECTED".equals(validated.failureReason())) {
			PolicyChunk top = llmResult.seenPoliciesById().values().iterator().next();
			List<PolicyCitation> cites = List.of(new PolicyCitation(top.policyId(), top.sectionTitle(), top.url()));
			metrics.recordFallback("POSTCHECK_REJECTED");
			String safePolicyText = "**" + top.sectionTitle() + "**\n" + top.body();
			return finishTurn(session, message, safePolicyText, "TIER_3_LLM",
					true, "POSTCHECK_REJECTED", List.of(), cites, List.of(), startNanos);
		}

		String reason = validated.failureReason() == null ? "LLM_ERROR" : validated.failureReason();
		if (isRecommendation && !prefetchedProducts.isEmpty()) {
			metrics.recordFallback(reason);
			String recFallback = "Dưới đây là một số sản phẩm đang còn hàng bạn có thể tham khảo. Bạn muốn lọc thêm theo ngành hàng hoặc mức giá nào không?";
			return finishTurn(session, message, recFallback, "TIER_3_LLM",
					true, reason, prefetchedProducts, List.of(),
					buildRecommendationPrompts(principal.isSeller()), startNanos);
		}
		metrics.recordFallback(reason);
		return finishTurn(session, message,
				buildNoAnswerReply(principal.isSeller()),
				"TIER_3_LLM", true, reason, List.of(), List.of(),
				buildRecoveryPrompts(principal.isSeller()), startNanos);
	}

	private List<ProductCard> prefetchProductsForTier3(
			AssistantPrincipal principal,
			SessionState session,
			ParsedQuery parsed,
			boolean isRecommendation,
			UUID currentProductId,
			PersonalizationContext personalization,
			String requestId) {
		try {
			if (parsed.hasShoppingIntent()) {
				List<ProductCard> searched = searchTier2WithRelaxation(parsed, principal.bearerToken(), requestId);
				if (!searched.isEmpty() || !isRecommendation) {
					return searched;
				}
			}
			if (isRecommendation) {
				if (parsed.categoryId() != null) {
					List<ProductCard> byCategory = filterValidStock(
							catalogClient.searchProducts(
									null, parsed.categoryId(), null,
									parsed.minPriceVnd(), parsed.maxPriceVnd(), 10, "ratingAverage,desc",
									principal.bearerToken(), requestId),
							parsed);
					if (!byCategory.isEmpty()) {
						return byCategory;
					}
				}
				Set<UUID> excludeIds = new LinkedHashSet<>();
				Set<UUID> anchorIds = new LinkedHashSet<>();
				if (currentProductId != null) {
					anchorIds.add(currentProductId);
					excludeIds.add(currentProductId);
				}
				for (ActivityItem item : personalization.cartItems()) {
					anchorIds.add(item.productId());
					excludeIds.add(item.productId());
				}
				for (ActivityItem item : personalization.purchasedItems()) {
					anchorIds.add(item.productId());
					excludeIds.add(item.productId());
				}
				for (ProductCard recent : personalization.recentlyViewed()) {
					if (recent.productId() != null) {
						anchorIds.add(recent.productId());
					}
				}
				if (anchorIds.isEmpty() && !session.shownProductIds().isEmpty()) {
					anchorIds.add(session.shownProductIds().getFirst());
				}

				List<UUID> topAnchors = anchorIds.stream().limit(3).toList();
				java.util.Map<UUID, ProductCard> collected = new java.util.LinkedHashMap<>();
				if (!topAnchors.isEmpty()) {
					List<CompletableFuture<List<ProductCard>>> relFutures = topAnchors.stream()
							.map(aid -> CompletableFuture.supplyAsync(
									() -> catalogClient.getRelatedProducts(aid, 6, principal.bearerToken(), requestId),
									virtualExecutor))
							.toList();
					for (CompletableFuture<List<ProductCard>> f : relFutures) {
						for (ProductCard card : filterValidStock(f.join(), parsed)) {
							if (card.productId() != null && !excludeIds.contains(card.productId())) {
								collected.putIfAbsent(card.productId(), card);
								if (collected.size() >= 5) {
									break;
								}
							}
						}
						if (collected.size() >= 5) {
							break;
						}
					}
				}
				if (collected.size() < 5) {
					List<ProductCard> topRated = filterValidStock(
							catalogClient.searchProducts(
									null, parsed.categoryId(), null,
									parsed.minPriceVnd(), parsed.maxPriceVnd(), 8, "ratingAverage,desc",
									principal.bearerToken(), requestId),
							parsed);
					for (ProductCard card : topRated) {
						if (card.productId() != null && !excludeIds.contains(card.productId())) {
							collected.putIfAbsent(card.productId(), card);
							if (collected.size() >= 5) {
								break;
							}
						}
					}
				}
				return List.copyOf(collected.values());
			}
		}
		catch (RuntimeException ignored) {
		}
		return List.of();
	}

	private List<ProductCard> resolveRecentlyViewedProducts(
			AssistantPrincipal principal, List<UUID> requestedIds, String requestId) {
		if (requestedIds == null || requestedIds.isEmpty()) {
			return List.of();
		}
		List<UUID> ids = requestedIds.stream()
				.filter(java.util.Objects::nonNull)
				.distinct()
				.limit(3)
				.toList();
		if (ids.isEmpty()) {
			return List.of();
		}
		List<CompletableFuture<ProductDetail>> futures = ids.stream()
				.map(id -> CompletableFuture.supplyAsync(
						() -> catalogClient.getProductDetail(id, principal.bearerToken(), requestId),
						virtualExecutor))
				.toList();
		List<ProductCard> out = new ArrayList<>(futures.size());
		for (CompletableFuture<ProductDetail> f : futures) {
			ProductDetail detail = f.join();
			if (detail != null) {
				out.add(detail.toCard());
			}
		}
		return out;
	}

	private List<ProductCard> searchTier2WithRelaxation(ParsedQuery parsed, String bearerToken, String requestId) {
		return searchTier2WithSort(parsed, parsed.sort(), bearerToken, requestId);
	}

	private List<ProductCard> searchTier2WithSort(
			ParsedQuery parsed, String sort, String bearerToken, String requestId) {
		int fetchSize = parsed.maxRating() != null ? 50 : 12;
		Long minSold = "soldCount,desc".equals(sort) ? 1L : null;
		Double effectiveMinRating = parsed.minRating() != null
				? parsed.minRating()
				: ("ratingAverage,asc".equals(sort) ? 0.1 : null);

		List<ProductCard> primary = filterValidStock(catalogClient.searchProducts(
				parsed.query(), parsed.categoryId(), null,
				parsed.minPriceVnd(), parsed.maxPriceVnd(), minSold, effectiveMinRating, fetchSize, sort,
				bearerToken, requestId), parsed);
		if (!primary.isEmpty()) {
			if (primary.size() < 5) {
				List<String> exactSyns = Tier2RuleParser.exactSynonyms(parsed.query());
				if (!exactSyns.isEmpty()) {
					Map<UUID, ProductCard> merged = new LinkedHashMap<>();
					for (ProductCard c : primary) {
						merged.put(c.productId(), c);
					}
					for (String syn : exactSyns) {
						if (merged.size() >= 5) {
							break;
						}
						List<ProductCard> extra = filterValidStock(catalogClient.searchProducts(
								syn, null, null,
								parsed.minPriceVnd(), parsed.maxPriceVnd(), minSold, effectiveMinRating, fetchSize, sort,
								bearerToken, requestId), parsed);
						for (ProductCard c : extra) {
							merged.putIfAbsent(c.productId(), c);
							if (merged.size() >= 5) {
								break;
							}
						}
					}
					return List.copyOf(merged.values());
				}
			}
			return primary;
		}
		if (parsed.categoryId() != null && parsed.query() != null && !parsed.query().isBlank()) {
			List<ProductCard> withoutCategory = filterValidStock(catalogClient.searchProducts(
					parsed.query(), null, null,
					parsed.minPriceVnd(), parsed.maxPriceVnd(), minSold, effectiveMinRating, fetchSize, sort,
					bearerToken, requestId), parsed);
			if (!withoutCategory.isEmpty()) {
				return withoutCategory;
			}
		}
		for (String fallbackQuery : Tier2RuleParser.fallbackQueries(parsed.query())) {
			List<ProductCard> fallback = filterValidStock(catalogClient.searchProducts(
					fallbackQuery, null, null,
					parsed.minPriceVnd(), parsed.maxPriceVnd(), minSold, effectiveMinRating, fetchSize, sort,
					bearerToken, requestId), parsed);
			if (!fallback.isEmpty()) {
				return fallback;
			}
		}
		return List.of();
	}

	private static List<ProductCard> filterValidStock(List<ProductCard> raw, ParsedQuery parsed) {
		return raw.stream()
				.filter(ProductCard::isInStock)
				.filter(card -> !PostCheckValidator.violatesPrice(card, parsed))
				.filter(card -> matchesRating(card, parsed))
				.limit(5)
				.toList();
	}

	private static boolean matchesRating(ProductCard card, ParsedQuery parsed) {
		if (parsed == null) {
			return true;
		}
		boolean needsRated = parsed.minRating() != null
				|| parsed.maxRating() != null
				|| "ratingAverage,asc".equals(parsed.sort());
		if (!needsRated) {
			return true;
		}
		if (card.ratingCount() != null && card.ratingCount() <= 0) {
			return false;
		}
		if (card.ratingAverage() == null) {
			return parsed.maxRating() == null;
		}
		double avg = card.ratingAverage();
		if (parsed.minRating() != null && avg < parsed.minRating() - 1e-6) {
			return false;
		}
		return parsed.maxRating() == null || avg <= parsed.maxRating() + 1e-6;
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
			List<String> suggestedPrompts,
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
		return new ChatResponse(session.sessionId(), tier, fallback, fallbackReason, answer, products, citations, suggestedPrompts);
	}

	private static boolean looksLikePreviousAnswerRepeat(String answer, List<TurnView> history) {
		String normAnswer = VietnameseText.normalize(answer);
		if (normAnswer.length() < 15 || history == null || history.isEmpty()) {
			return false;
		}
		for (int i = history.size() - 1; i >= 0; i--) {
			TurnView t = history.get(i);
			if (!"ASSISTANT".equalsIgnoreCase(t.role())) {
				continue;
			}
			String prevNorm = VietnameseText.normalize(t.content());
			if (prevNorm.isEmpty()) {
				continue;
			}
			if (normAnswer.equals(prevNorm)) {
				return true;
			}
			List<String> ansWords = VietnameseText.words(normAnswer);
			Set<String> prevWordSet = Set.copyOf(VietnameseText.words(prevNorm));
			if (ansWords.size() >= 6 && !prevWordSet.isEmpty()) {
				long overlap = ansWords.stream().filter(prevWordSet::contains).count();
				double ratio = (double) overlap / ansWords.size();
				if (ratio >= 0.85 && Math.abs(ansWords.size() - prevWordSet.size()) <= Math.max(4, ansWords.size() / 4)) {
					return true;
				}
			}
			break;
		}
		return false;
	}

	private static boolean looksLikeNoAnswerReply(String answer) {
		String norm = VietnameseText.normalize(answer);
		if (norm.isEmpty()) {
			return false;
		}
		return norm.contains("chua co thong tin")
				|| norm.contains("khong co thong tin")
				|| norm.contains("chua tim thay thong tin")
				|| norm.contains("ngoai pham vi")
				|| norm.contains("khong ho tro chu de")
				|| norm.contains("chua ho tro chu de");
	}

	private static String buildNoAnswerReply(boolean isSeller) {
		if (isSeller) {
			return "Xin lỗi, tôi chưa có thông tin phù hợp cho câu hỏi này hoặc nội dung nằm ngoài phạm vi hỗ trợ của sàn. Bạn có thể hỏi về quy định người bán, hoa hồng 5%, tồn kho hoặc rút tiền.";
		}
		return "Xin lỗi, tôi chưa có thông tin phù hợp cho câu hỏi này hoặc nội dung nằm ngoài phạm vi hỗ trợ của sàn. Bạn có thể thử tìm sản phẩm theo tên/mức giá hoặc hỏi về chính sách đặt hàng, hủy đơn và hoàn tiền.";
	}

	private static List<String> buildRecoveryPrompts(boolean isSeller) {
		return isSeller ? Tier0GreetingHandler.SELLER_STARTER_PROMPTS : Tier0GreetingHandler.CUSTOMER_STARTER_PROMPTS;
	}

	private static List<String> buildRecommendationPrompts(boolean isSeller) {
		if (isSeller) {
			return Tier0GreetingHandler.SELLER_STARTER_PROMPTS;
		}
		return List.of(
				"Sản phẩm dưới 500k đánh giá cao",
				"Tìm sản phẩm từ 500k đến 2 triệu",
				"5 sản phẩm mới nhất",
				"Tìm laptop dưới 20 triệu");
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
		String ratingNote = describeRatingFilter(parsed);
		if (!ratingNote.isEmpty()) {
			sb.append(" (").append(ratingNote).append(')');
		}
		if (parsed.maxPriceVnd() != null) {
			sb.append(" dưới ").append(String.format("%,d", parsed.maxPriceVnd()).replace(',', '.')).append("đ");
		}
		sb.append(". Bạn có thể thử nới khoảng giá hoặc bỏ bớt từ khóa chi tiết để xem nhiều lựa chọn hơn.");
		return sb.toString();
	}

	private static String buildTier2Reply(ParsedQuery parsed, List<ProductCard> inStock) {
		StringBuilder sb = new StringBuilder("Tìm thấy ").append(inStock.size()).append(" sản phẩm");
		if ("soldCount,desc".equals(parsed.sort())) {
			sb.append(" bán chạy nhất");
		}
		else if ("ratingAverage,desc".equals(parsed.sort())) {
			sb.append(" có đánh giá cao nhất");
		}
		else if ("ratingAverage,asc".equals(parsed.sort())) {
			sb.append(" có đánh giá thấp nhất");
		}
		else if ("priceVnd,asc".equals(parsed.sort())) {
			sb.append(" giá thấp nhất");
		}
		else if ("priceVnd,desc".equals(parsed.sort())) {
			sb.append(" giá cao nhất");
		}
		String ratingNote = describeRatingFilter(parsed);
		if (!ratingNote.isEmpty()) {
			sb.append(" (").append(ratingNote).append(')');
		}
		sb.append(" phù hợp");
		appendPriceClause(sb, parsed);
		sb.append(':');
		return sb.toString();
	}

	private static void appendPriceClause(StringBuilder sb, ParsedQuery parsed) {
		if (parsed == null) {
			return;
		}
		if (parsed.minPriceVnd() != null && parsed.maxPriceVnd() != null) {
			sb.append(" từ ").append(formatVnd(parsed.minPriceVnd()))
					.append(" đến ").append(formatVnd(parsed.maxPriceVnd()));
		}
		else if (parsed.maxPriceVnd() != null) {
			sb.append(" dưới ").append(formatVnd(parsed.maxPriceVnd()));
		}
		else if (parsed.minPriceVnd() != null) {
			sb.append(" trên ").append(formatVnd(parsed.minPriceVnd()));
		}
	}

	private static String formatVnd(long vnd) {
		return String.format("%,d", vnd).replace(',', '.') + "đ";
	}

	private static String describeRatingFilter(ParsedQuery parsed) {
		if (parsed == null || (parsed.minRating() == null && parsed.maxRating() == null)) {
			return "";
		}
		Double min = parsed.minRating();
		Double max = parsed.maxRating();
		if (min != null && max != null) {
			if (min >= 4.95 && max >= 4.95) {
				return "đánh giá 5 sao";
			}
			if (min <= 0.2) {
				return "dưới " + formatStar(max + 0.01) + " sao";
			}
			if (Math.abs((max - min) - 0.99) < 0.005) {
				return "đánh giá " + Math.round(min) + " sao";
			}
			return "đánh giá " + formatStar(min) + "–" + formatStar(max) + " sao";
		}
		if (min != null && min > 0.2) {
			return "từ " + formatStar(min) + " sao trở lên";
		}
		return "";
	}

	private static String formatStar(double val) {
		return Math.abs(val - Math.rint(val)) < 1e-6 ? Long.toString(Math.round(val)) : String.format("%.1f", val);
	}
}
