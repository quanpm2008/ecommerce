package com.example.assistant_service.llm;

import com.example.assistant_service.client.CustomerActivityClient.ActivityItem;
import com.example.assistant_service.client.OwnAccountDataClient;
import com.example.assistant_service.client.ProductCatalogClient;
import com.example.assistant_service.client.ProductCatalogClient.CategorySummary;
import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.client.ProductCatalogClient.ProductDetail;
import com.example.assistant_service.config.AssistantProperties;
import com.example.assistant_service.dto.AssistantDtos.TurnView;
import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import com.example.assistant_service.knowledge.PolicyBm25Index;
import com.example.assistant_service.knowledge.PolicyBm25Index.ScoredChunk;
import com.example.assistant_service.knowledge.VietnameseText;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.Tier2RuleParser;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tier 3 Gemini Flash Lite tool-use client using Google Generative Language REST API.
 * Enforces hard price constraints at tool boundary, executes multi-tool calls in parallel on Virtual Threads,
 * and forces structured termination via the mandatory `answer` function declaration.
 */
@Component
public class GeminiAssistantClient implements AssistantLlmClient {

	private static final Logger log = LoggerFactory.getLogger(GeminiAssistantClient.class);
	private static final Set<String> OWN_DATA_TOOLS = Set.of(
			"get_my_cart",
			"get_my_orders",
			"get_my_order_detail",
			"get_my_payment",
			"get_my_refunds",
			"get_my_spending_summary",
			"get_my_pending_checkout",
			"get_my_checkout_detail",
			"get_my_address_summary",
			"get_my_account_status",
			"get_my_notifications",
			"get_seller_orders",
			"get_seller_order_detail",
			"get_seller_wallet",
			"get_seller_wallet_transactions",
			"get_seller_withdrawals",
			"get_seller_withdrawal_detail",
			"get_seller_revenue_summary",
			"get_seller_settlements",
			"get_seller_catalog",
			"get_seller_product_detail",
			"get_seller_inventory_alerts",
			"get_seller_inventory_movements");

	private final RestClient restClient;
	private final AssistantProperties properties;
	private final ProductCatalogClient catalogClient;
	private final OwnAccountDataClient ownAccountDataClient;
	private final PolicyBm25Index bm25Index;
	private final ExecutorService virtualExecutor;
	private final JsonMapper json;

	public GeminiAssistantClient(
			RestClient.Builder directBuilder,
			AssistantProperties properties,
			ProductCatalogClient catalogClient,
			OwnAccountDataClient ownAccountDataClient,
			PolicyBm25Index bm25Index,
			ExecutorService virtualExecutor,
			JsonMapper json) {
		this.properties = properties;
		this.catalogClient = catalogClient;
		this.ownAccountDataClient = ownAccountDataClient;
		this.bm25Index = bm25Index;
		this.virtualExecutor = virtualExecutor;
		this.json = json;

		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.clients().connectTimeoutMs());
		factory.setReadTimeout((int) Math.max(2000L, properties.llm().turnTimeoutMs()));
		String baseUrl = properties.llm().baseUrl();
		this.restClient = directBuilder
				.baseUrl((baseUrl == null || baseUrl.isBlank()) ? "https://generativelanguage.googleapis.com" : baseUrl.strip())
				.requestFactory(factory)
				.build();
	}

	@Override
	public LlmResult generateAnswer(LlmRequest request) {
		String apiKey = properties.llm().apiKey();
		if (apiKey == null || apiKey.isBlank()) {
			return LlmResult.failure("LLM_ERROR", false, false, false, Map.of(), Map.of(), 0, 0);
		}

		Map<UUID, ProductCard> seenProducts = new LinkedHashMap<>();
		if (request.currentProduct() != null && request.currentProduct().productId() != null) {
			seenProducts.put(request.currentProduct().productId(), request.currentProduct().toCard());
		}
		for (ProductCard card : request.shownProducts()) {
			if (card.productId() != null) {
				seenProducts.put(card.productId(), card);
			}
		}
		for (ProductCard card : request.prefetchedProducts()) {
			if (card.productId() != null) {
				seenProducts.put(card.productId(), card);
			}
		}

		Map<String, PolicyChunk> seenPolicies = new LinkedHashMap<>();
		for (PolicyChunk chunk : request.prefetchedPolicies()) {
			seenPolicies.put(chunk.policyId(), chunk);
		}

		List<Object> contents = new ArrayList<>(buildInitialContents(request));
		int totalIn = 0;
		int totalOut = 0;
		boolean explicitPolicyToolCalled = false;
		boolean policyToolCalled = !seenPolicies.isEmpty();
		boolean ownDataToolCalled = false;
		int maxRounds = Math.max(1, properties.llm().maxToolRounds()) + 1;
		boolean retriedTransient503 = false;

		for (int round = 0; round < maxRounds; round++) {
			if (System.nanoTime() >= request.deadlineNanos()) {
				return LlmResult.failure("TIMEOUT", true, false, false, seenProducts, seenPolicies,
						totalIn, totalOut, explicitPolicyToolCalled);
			}
			boolean forceAnswer = (round == maxRounds - 1);
			Map<String, Object> body = buildRequestPayload(request, contents, forceAnswer);
			JsonNode response;
			try {
				byte[] rawBytes = restClient.post()
						.uri("/v1beta/models/{model}:generateContent", properties.llm().model())
						.header("x-goog-api-key", apiKey)
						.header("Accept", MediaType.APPLICATION_JSON_VALUE)
						.contentType(MediaType.APPLICATION_JSON)
						.body(body)
						.retrieve()
						.body(byte[].class);
				String raw = rawBytes == null ? "" : new String(rawBytes, StandardCharsets.UTF_8);
				if (raw.isBlank()) {
					throw new IllegalStateException("Empty Gemini response body");
				}
				response = json.readTree(raw);
			}
			catch (ResourceAccessException ex) {
				boolean isTimeout = ex.getCause() instanceof SocketTimeoutException;
				log.warn("Gemini API access error round={} timeout={} msg={}", round, isTimeout, ex.getMessage());
				return LlmResult.failure(isTimeout ? "TIMEOUT" : "LLM_ERROR", isTimeout, false, false,
						seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
			}
			catch (RestClientResponseException ex) {
				int status = ex.getStatusCode().value();
				log.warn("Gemini API HTTP error round={} status={} body={}",
						round, status, truncate(ex.getResponseBodyAsString(), 240));
				if ((status == 503 || status == 502 || status == 500) && !retriedTransient503
						&& (request.deadlineNanos() - System.nanoTime()) > 2_500_000_000L) {
					retriedTransient503 = true;
					try {
						Thread.sleep(500);
					}
					catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return LlmResult.failure("LLM_ERROR", false, false, false,
								seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
					}
					round--;
					continue;
				}
				return LlmResult.failure("LLM_ERROR", false, false, false,
						seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
			}
			catch (RuntimeException ex) {
				log.warn("Gemini API unexpected error round={} type={} msg={}",
						round, ex.getClass().getSimpleName(), ex.getMessage());
				if (!retriedTransient503 && (request.deadlineNanos() - System.nanoTime()) > 2_500_000_000L) {
					retriedTransient503 = true;
					try {
						Thread.sleep(500);
					}
					catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return LlmResult.failure("LLM_ERROR", false, false, false,
								seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
					}
					round--;
					continue;
				}
				return LlmResult.failure("LLM_ERROR", false, false, false,
						seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
			}

			JsonNode usage = response.path("usageMetadata");
			totalIn += usage.path("promptTokenCount").asInt(0);
			totalOut += usage.path("candidatesTokenCount").asInt(0);

			JsonNode candidates = response.path("candidates");
			if (!candidates.isArray() || candidates.isEmpty()) {
				return LlmResult.failure("LLM_ERROR", false, false, true,
						seenProducts, seenPolicies, totalIn, totalOut);
			}
			JsonNode candidate = candidates.get(0);
			String finishReason = candidate.path("finishReason").asString("");
			if ("MAX_TOKENS".equals(finishReason)) {
				return LlmResult.failure("POSTCHECK_REJECTED", false, true, false,
						seenProducts, seenPolicies, totalIn, totalOut);
			}
			if ("SAFETY".equals(finishReason) || "RECITATION".equals(finishReason) || "PROHIBITED_CONTENT".equals(finishReason)) {
				return LlmResult.failure("POSTCHECK_REJECTED", false, false, true,
						seenProducts, seenPolicies, totalIn, totalOut);
			}

			JsonNode parts = candidate.path("content").path("parts");
			List<FunctionCall> calls = extractFunctionCalls(parts);
			if (calls.isEmpty()) {
				String fallbackText = extractText(parts);
				if (fallbackText.isBlank()) {
					return LlmResult.failure("LLM_ERROR", false, false, true,
							seenProducts, seenPolicies, totalIn, totalOut, explicitPolicyToolCalled);
				}
				return new LlmResult(true, false, false, false, null, fallbackText,
						List.of(), List.of(), Map.copyOf(seenProducts), Map.copyOf(seenPolicies),
						totalIn, totalOut, policyToolCalled, explicitPolicyToolCalled, ownDataToolCalled);
			}

			for (FunctionCall call : calls) {
				if ("answer".equals(call.name())) {
					String answerText = call.args().path("text").asString("");
					List<UUID> claimedProducts = parseUuidArray(call.args().path("productIds"));
					List<String> claimedPolicies = parseStringArray(call.args().path("policyIds"));
					return new LlmResult(true, false, false, false, null, answerText,
							claimedProducts, claimedPolicies, Map.copyOf(seenProducts), Map.copyOf(seenPolicies),
							totalIn, totalOut, policyToolCalled, explicitPolicyToolCalled, ownDataToolCalled);
				}
			}

			// Preserve exact model content (including thoughtSignature and functionCall.id) for Gemini 3.5+ multi-turn tool calls
			contents.add(candidate.path("content"));
			List<CompletableFuture<ToolOutput>> futures = calls.stream()
					.map(call -> CompletableFuture.supplyAsync(
							() -> executeTool(call, request, seenProducts, seenPolicies), virtualExecutor))
					.toList();

			List<Map<String, Object>> responseParts = new ArrayList<>();
			for (CompletableFuture<ToolOutput> future : futures) {
				ToolOutput output = future.join();
				if ("get_policy".equals(output.name())) {
					policyToolCalled = true;
					explicitPolicyToolCalled = true;
				}
				if (OWN_DATA_TOOLS.contains(output.name())) {
					ownDataToolCalled = true;
				}
				Map<String, Object> fnResp = new LinkedHashMap<>();
				fnResp.put("name", output.name());
				if (output.callId() != null && !output.callId().isBlank()) {
					fnResp.put("id", output.callId());
				}
				fnResp.put("response", Map.of("result", output.payload()));
				responseParts.add(Map.of("functionResponse", fnResp));
			}
			contents.add(Map.of("role", "user", "parts", responseParts));
		}

		return LlmResult.failure("TIMEOUT", true, false, false, seenProducts, seenPolicies, totalIn, totalOut);
	}

	private ToolOutput executeTool(
			FunctionCall call,
			LlmRequest request,
			Map<UUID, ProductCard> seenProducts,
			Map<String, PolicyChunk> seenPolicies) {
		AssistantPrincipal principal = request.principal();
		return switch (call.name()) {
			case "search_products" -> {
				String query = call.args().path("query").asString("");
				String catName = call.args().path("categoryName").asString("");
				UUID sellerId = parseSingleUuid(call.args().path("sellerId"));
				Long argMin = call.args().hasNonNull("minPriceVnd") ? call.args().path("minPriceVnd").asLong() : null;
				Long argMax = call.args().hasNonNull("maxPriceVnd") ? call.args().path("maxPriceVnd").asLong() : null;
				Long argMinSold = call.args().hasNonNull("minSoldCount") ? call.args().path("minSoldCount").asLong() : null;
				Double argMinRating = call.args().hasNonNull("minRating") ? call.args().path("minRating").asDouble() : null;
				Double argMaxRating = call.args().hasNonNull("maxRating") ? call.args().path("maxRating").asDouble() : null;
				String sort = call.args().path("sort").asString("createdAt,desc");
				if ("ratingAverage,asc".equals(sort) && (argMinRating == null || argMinRating <= 0)) {
					argMinRating = 0.1;
				}
				int fetchSize = argMaxRating != null ? 50 : 10;

				// Hard price constraints from the user's message override model args (REQ-AST-005).
				Long effectiveMin = clampMin(argMin, request.parsedHints().minPriceVnd());
				Long effectiveMax = clampMax(argMax, request.parsedHints().maxPriceVnd());
				Double finalMinRating = argMinRating;
				Double finalMaxRating = argMaxRating;

				UUID categoryId = resolveCategoryId(catName, request.categories());
				try {
					List<ProductCard> results = catalogClient.searchProducts(
							query, categoryId, sellerId, effectiveMin, effectiveMax, argMinSold, finalMinRating, fetchSize, sort,
							principal.bearerToken(), request.requestId());
					if (results.isEmpty() && categoryId != null && query != null && !query.isBlank()) {
						results = catalogClient.searchProducts(
								query, null, sellerId, effectiveMin, effectiveMax, argMinSold, finalMinRating, fetchSize, sort,
								principal.bearerToken(), request.requestId());
					}
					if (results.isEmpty()) {
						for (String fallbackQuery : Tier2RuleParser.fallbackQueries(query)) {
							results = catalogClient.searchProducts(
									fallbackQuery, null, sellerId, effectiveMin, effectiveMax, argMinSold, finalMinRating, fetchSize, sort,
									principal.bearerToken(), request.requestId());
							if (!results.isEmpty()) {
								break;
							}
						}
					}
					else if (results.size() < 5) {
						List<String> exactSyns = Tier2RuleParser.exactSynonyms(query);
						if (!exactSyns.isEmpty()) {
							Map<UUID, ProductCard> merged = new LinkedHashMap<>();
							for (ProductCard c : results) {
								if (c.productId() != null) {
									merged.put(c.productId(), c);
								}
							}
							for (String syn : exactSyns) {
								if (merged.size() >= 6) {
									break;
								}
								List<ProductCard> extra = catalogClient.searchProducts(
										syn, null, sellerId, effectiveMin, effectiveMax, argMinSold, finalMinRating, fetchSize, sort,
										principal.bearerToken(), request.requestId());
								for (ProductCard c : extra) {
									if (c.productId() != null) {
										merged.putIfAbsent(c.productId(), c);
									}
									if (merged.size() >= 6) {
										break;
									}
								}
							}
							results = List.copyOf(merged.values());
						}
					}
					if (finalMaxRating != null || finalMinRating != null) {
						results = results.stream()
								.filter(c -> c.ratingCount() == null || c.ratingCount() > 0)
								.filter(c -> c.ratingAverage() == null || (
										(finalMinRating == null || c.ratingAverage() >= finalMinRating - 1e-6)
										&& (finalMaxRating == null || c.ratingAverage() <= finalMaxRating + 1e-6)))
								.limit(8)
								.toList();
					}
					synchronized (seenProducts) {
						for (ProductCard card : results) {
							if (card.productId() != null) {
								seenProducts.put(card.productId(), card);
							}
						}
					}
					yield new ToolOutput("search_products", call.id(), Map.of("products", results));
				}
				catch (RuntimeException ex) {
					yield new ToolOutput("search_products", call.id(), Map.of("error", "catalog_unavailable", "products", List.of()));
				}
			}
			case "get_products" -> {
				List<UUID> ids = parseUuidArray(call.args().path("productIds")).stream()
						.distinct()
						.limit(4)
						.toList();
				List<CompletableFuture<ProductDetail>> detailFutures = ids.stream()
						.map(id -> CompletableFuture.supplyAsync(
								() -> catalogClient.getProductDetail(id, principal.bearerToken(), request.requestId()),
								virtualExecutor))
						.toList();
				List<ProductDetail> details = new ArrayList<>();
				for (CompletableFuture<ProductDetail> f : detailFutures) {
					ProductDetail detail = f.join();
					if (detail != null) {
						details.add(detail);
						synchronized (seenProducts) {
							seenProducts.put(detail.productId(), detail.toCard());
						}
					}
				}
				yield new ToolOutput("get_products", call.id(), Map.of("products", details));
			}
			case "get_related_products" -> {
				UUID targetId = parseSingleUuid(call.args().path("productId"));
				if (targetId == null) {
					yield new ToolOutput("get_related_products", call.id(), Map.of("products", List.of()));
				}
				List<ProductCard> related = catalogClient.getRelatedProducts(
						targetId, 6, principal.bearerToken(), request.requestId());
				synchronized (seenProducts) {
					for (ProductCard card : related) {
						if (card.productId() != null) {
							seenProducts.put(card.productId(), card);
						}
					}
				}
				yield new ToolOutput("get_related_products", call.id(), Map.of("products", related));
			}
			case "get_alternative_products" -> {
				UUID targetId = parseSingleUuid(call.args().path("productId"));
				if (targetId == null) {
					yield new ToolOutput("get_alternative_products", call.id(), Map.of("products", List.of()));
				}
				List<ProductCard> alternatives = catalogClient.getAlternatives(
						targetId, 6, principal.bearerToken(), request.requestId());
				synchronized (seenProducts) {
					for (ProductCard card : alternatives) {
						if (card.productId() != null) {
							seenProducts.put(card.productId(), card);
						}
					}
				}
				yield new ToolOutput("get_alternative_products", call.id(), Map.of("products", alternatives));
			}
			case "get_product_reviews" -> {
				UUID targetId = parseSingleUuid(call.args().path("productId"));
				Integer rating = call.args().hasNonNull("rating") ? call.args().path("rating").asInt() : null;
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_product_reviews", call.id(),
						catalogClient.getProductReviews(targetId, rating, limit, principal.bearerToken(), request.requestId()));
			}
			case "list_categories" -> {
				List<String> names = request.categories().stream()
						.map(CategorySummary::categoryName)
						.toList();
				yield new ToolOutput("list_categories", call.id(), Map.of("categories", names, "total", names.size()));
			}
			case "search_shops" -> {
				String query = call.args().path("query").asString("");
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("search_shops", call.id(),
						ownAccountDataClient.searchPublicShops(query, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_shop_detail" -> {
				UUID sellerId = parseSingleUuid(call.args().path("sellerId"));
				yield new ToolOutput("get_shop_detail", call.id(),
						ownAccountDataClient.getPublicShopDetail(sellerId, principal.bearerToken(), request.requestId()));
			}
			case "get_policy" -> {
				String query = call.args().path("query").asString("");
				List<ScoredChunk> hits = bm25Index.search(query, request.allowedAudiences(), 4, PolicyBm25Index.DEFAULT_TOOL_MIN_SCORE);
				List<Map<String, String>> chunks = new ArrayList<>();
				synchronized (seenPolicies) {
					for (ScoredChunk hit : hits) {
						PolicyChunk c = hit.chunk();
						seenPolicies.put(c.policyId(), c);
						chunks.add(Map.of(
								"policyId", c.policyId(),
								"title", c.docTitle() + " - " + c.sectionTitle(),
								"content", c.body()));
					}
				}
				yield new ToolOutput("get_policy", call.id(), Map.of("policies", chunks));
			}
			case "get_my_cart" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_cart", call.id(), Map.of("error", "forbidden_role"));
				}
				yield new ToolOutput("get_my_cart", call.id(),
						ownAccountDataClient.getCustomerCart(principal.bearerToken(), request.requestId()));
			}
			case "get_my_orders" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_orders", call.id(), Map.of("error", "forbidden_role"));
				}
				String status = call.args().path("status").asString("");
				String query = call.args().path("query").asString("");
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_my_orders", call.id(),
						ownAccountDataClient.getCustomerOrders(status, query, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_my_order_detail" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_order_detail", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID orderId = parseSingleUuid(call.args().path("orderId"));
				yield new ToolOutput("get_my_order_detail", call.id(),
						ownAccountDataClient.getCustomerOrderDetail(orderId, principal.bearerToken(), request.requestId()));
			}
			case "get_my_payment" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_payment", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID checkoutSessionId = parseSingleUuid(call.args().path("checkoutSessionId"));
				yield new ToolOutput("get_my_payment", call.id(),
						ownAccountDataClient.getCustomerPaymentByCheckout(checkoutSessionId, principal.bearerToken(), request.requestId()));
			}
			case "get_my_spending_summary" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_spending_summary", call.id(), Map.of("error", "forbidden_role"));
				}
				String from = call.args().path("from").asString("");
				String to = call.args().path("to").asString("");
				yield new ToolOutput("get_my_spending_summary", call.id(),
						ownAccountDataClient.getCustomerSpendingSummary(from, to, principal.bearerToken(), request.requestId()));
			}
			case "get_my_pending_checkout" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_pending_checkout", call.id(), Map.of("error", "forbidden_role"));
				}
				yield new ToolOutput("get_my_pending_checkout", call.id(),
						ownAccountDataClient.getCustomerPendingCheckout(principal.bearerToken(), request.requestId()));
			}
			case "get_my_checkout_detail" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_checkout_detail", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID checkoutSessionId = parseSingleUuid(call.args().path("checkoutSessionId"));
				yield new ToolOutput("get_my_checkout_detail", call.id(),
						ownAccountDataClient.getCustomerCheckoutDetail(checkoutSessionId, principal.bearerToken(), request.requestId()));
			}
			case "get_my_refunds" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_refunds", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID checkoutSessionId = parseSingleUuid(call.args().path("checkoutSessionId"));
				yield new ToolOutput("get_my_refunds", call.id(),
						ownAccountDataClient.getCustomerRefundsByCheckout(checkoutSessionId, principal.bearerToken(), request.requestId()));
			}
			case "get_my_address_summary" -> {
				if (principal.isSeller()) {
					yield new ToolOutput("get_my_address_summary", call.id(), Map.of("error", "forbidden_role"));
				}
				yield new ToolOutput("get_my_address_summary", call.id(),
						ownAccountDataClient.getCustomerAddressSummary(principal.bearerToken(), request.requestId()));
			}
			case "get_my_account_status" -> new ToolOutput("get_my_account_status", call.id(),
					ownAccountDataClient.getMyAccountStatus(principal.isSeller(), principal.bearerToken(), request.requestId()));
			case "get_my_notifications" -> {
				boolean unreadOnly = call.args().path("unreadOnly").asBoolean(false);
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_my_notifications", call.id(),
						ownAccountDataClient.getMyNotifications(unreadOnly, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_orders" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_orders", call.id(), Map.of("error", "forbidden_role"));
				}
				String status = call.args().path("status").asString("");
				String query = call.args().path("query").asString("");
				String sort = call.args().path("sort").asString("");
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_seller_orders", call.id(),
						ownAccountDataClient.getSellerOrders(status, query, sort, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_order_detail" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_order_detail", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID orderId = parseSingleUuid(call.args().path("orderId"));
				yield new ToolOutput("get_seller_order_detail", call.id(),
						ownAccountDataClient.getSellerOrderDetail(orderId, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_wallet" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_wallet", call.id(), Map.of("error", "forbidden_role"));
				}
				yield new ToolOutput("get_seller_wallet", call.id(),
						ownAccountDataClient.getSellerWallet(principal.bearerToken(), request.requestId()));
			}
			case "get_seller_wallet_transactions" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_wallet_transactions", call.id(), Map.of("error", "forbidden_role"));
				}
				String type = call.args().path("type").asString("");
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_seller_wallet_transactions", call.id(),
						ownAccountDataClient.getSellerWalletTransactions(type, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_withdrawals" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_withdrawals", call.id(), Map.of("error", "forbidden_role"));
				}
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_seller_withdrawals", call.id(),
						ownAccountDataClient.getSellerWithdrawals(limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_withdrawal_detail" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_withdrawal_detail", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID withdrawalId = parseSingleUuid(call.args().path("withdrawalId"));
				yield new ToolOutput("get_seller_withdrawal_detail", call.id(),
						ownAccountDataClient.getSellerWithdrawalDetail(withdrawalId, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_revenue_summary" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_revenue_summary", call.id(), Map.of("error", "forbidden_role"));
				}
				String from = call.args().path("from").asString("");
				String to = call.args().path("to").asString("");
				yield new ToolOutput("get_seller_revenue_summary", call.id(),
						ownAccountDataClient.getSellerRevenueSummary(from, to, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_catalog" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_catalog", call.id(), Map.of("error", "forbidden_role"));
				}
				String status = call.args().path("status").asString("").strip();
				String stock = call.args().path("stock").asString("").strip();
				String query = call.args().path("query").asString("").strip();
				String sort = call.args().path("sort").asString("").strip();
				int limit = Math.max(1, Math.min(call.args().path("limit").asInt(5), 10));
				boolean rankingByPublicMetrics = (status.isBlank() || "SELLING".equalsIgnoreCase(status))
						&& stock.isBlank()
						&& ("soldCount,desc".equals(sort) || "ratingAverage,desc".equals(sort) || "ratingAverage,asc".equals(sort));
				if (rankingByPublicMetrics) {
					Long minSold = "soldCount,desc".equals(sort) ? 1L : null;
					Double minRating = "ratingAverage,asc".equals(sort) ? 0.1 : null;
					try {
						List<ProductCard> results = catalogClient.searchProducts(
								query, null, principal.userId(), null, null, minSold, minRating, limit, sort,
								principal.bearerToken(), request.requestId());
						synchronized (seenProducts) {
							for (ProductCard card : results) {
								if (card.productId() != null) {
									seenProducts.put(card.productId(), card);
								}
							}
						}
						yield new ToolOutput("get_seller_catalog", call.id(), Map.of("products", results, "sort", sort));
					}
					catch (RuntimeException ex) {
						yield new ToolOutput("get_seller_catalog", call.id(), Map.of("error", "catalog_unavailable"));
					}
				}
				yield new ToolOutput("get_seller_catalog", call.id(),
						ownAccountDataClient.getSellerProducts(status, stock, query, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_inventory_alerts" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_inventory_alerts", call.id(), Map.of("error", "forbidden_role"));
				}
				boolean lowStockOnly = call.args().path("lowStockOnly").asBoolean(true);
				int limit = call.args().path("limit").asInt(10);
				yield new ToolOutput("get_seller_inventory_alerts", call.id(),
						ownAccountDataClient.getSellerInventoryAlerts(lowStockOnly, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_settlements" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_settlements", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID orderId = parseSingleUuid(call.args().path("orderId"));
				String status = call.args().path("status").asString("");
				String from = call.args().path("from").asString("");
				String to = call.args().path("to").asString("");
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_seller_settlements", call.id(),
						ownAccountDataClient.getSellerSettlements(orderId, status, from, to, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_inventory_movements" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_inventory_movements", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID productId = parseSingleUuid(call.args().path("productId"));
				int limit = call.args().path("limit").asInt(5);
				yield new ToolOutput("get_seller_inventory_movements", call.id(),
						ownAccountDataClient.getSellerInventoryMovements(productId, limit, principal.bearerToken(), request.requestId()));
			}
			case "get_seller_product_detail" -> {
				if (!principal.isSeller()) {
					yield new ToolOutput("get_seller_product_detail", call.id(), Map.of("error", "forbidden_role"));
				}
				UUID productId = parseSingleUuid(call.args().path("productId"));
				yield new ToolOutput("get_seller_product_detail", call.id(),
						ownAccountDataClient.getSellerProductDetail(productId, principal.bearerToken(), request.requestId()));
			}
			default -> new ToolOutput(call.name(), call.id(), Map.of("error", "unknown_tool"));
		};
	}

	private Map<String, Object> buildRequestPayload(
			LlmRequest request, List<Object> contents, boolean forceAnswer) {
		Map<String, Object> generationConfig = new LinkedHashMap<>();
		generationConfig.put("temperature", 0.2);
		generationConfig.put("maxOutputTokens", properties.llm().maxOutputTokens());
		if (properties.llm().thinkingLevel() != null && !properties.llm().thinkingLevel().isBlank()) {
			generationConfig.put("thinkingConfig", Map.of("thinkingLevel", properties.llm().thinkingLevel().strip()));
		}
		else if (properties.llm().thinkingBudget() >= 0) {
			generationConfig.put("thinkingConfig", Map.of("thinkingBudget", properties.llm().thinkingBudget()));
		}

		Map<String, Object> fcConfig = forceAnswer
				? Map.of("mode", "ANY", "allowedFunctionNames", List.of("answer"))
				: Map.of("mode", "AUTO");

		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", buildSystemPrompt(request)))));
		payload.put("contents", contents);
		payload.put("tools", List.of(Map.of("functionDeclarations", toolDeclarations(request.categories(), request.principal()))));
		payload.put("toolConfig", Map.of("functionCallingConfig", fcConfig));
		payload.put("generationConfig", generationConfig);
		return payload;
	}

	private static String buildSystemPrompt(LlmRequest request) {
		String roleDesc = request.principal().isSeller()
				? "Người dùng hiện tại là Người bán (SELLER)."
				: "Người dùng hiện tại là Khách hàng (CUSTOMER).";
		String ownToolsHint = request.principal().isSeller()
				? "`get_seller_orders`, `get_seller_order_detail`, `get_seller_wallet`, `get_seller_wallet_transactions`, `get_seller_withdrawals`, `get_seller_withdrawal_detail`, `get_seller_revenue_summary`, `get_seller_settlements`, `get_seller_catalog`, `get_seller_product_detail`, `get_seller_inventory_alerts`, `get_seller_inventory_movements`, `get_my_account_status`, `get_my_notifications`"
				: "`get_my_cart`, `get_my_orders`, `get_my_order_detail`, `get_my_payment`, `get_my_refunds`, `get_my_spending_summary`, `get_my_pending_checkout`, `get_my_checkout_detail`, `get_my_address_summary`, `get_my_account_status`, `get_my_notifications`";
		String todayVn = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).toString();
		StringBuilder sb = new StringBuilder();
		sb.append("Bạn là trợ lý mua sắm và giải đáp chính sách của sàn thương mại điện tử đa người bán. ")
				.append(roleDesc).append(" Ngày hiện tại theo múi giờ Việt Nam (GMT+7): ").append(todayVn)
				.append(" (dùng mốc này để tính `from`/`to` định dạng `YYYY-MM-DD` khi người dùng hỏi hôm nay, tuần này, tháng này, tháng trước hoặc tháng qua).\n")
				.append("Quy tắc bắt buộc:\n")
				.append("1. Trả lời bằng tiếng Việt rõ ràng, ngắn gọn (dùng in đậm hoặc danh sách gạch đầu dòng, KHÔNG dùng bảng Markdown và KHÔNG tự chèn link URL).\n")
				.append("2. Chỉ được nhắc tên, giá, tồn kho của sản phẩm trả về từ công cụ `search_products`/`get_products`/`get_related_products`/`get_alternative_products` hoặc dữ liệu đính kèm lượt này. Không gợi ý sản phẩm hết hàng (`OUT_OF_STOCK`). Khi khách tìm sản phẩm của một cửa hàng/shop cụ thể theo tên (ví dụ `shop Bé Yêu Kids`), hãy gọi `search_shops` với tên shop (bỏ chữ `shop`/`cửa hàng`) để lấy `sellerId`, rồi gọi `search_products` kèm `sellerId` (không đưa chữ `shop` vào `query`). Khi khách hỏi chất lượng, ưu nhược điểm hoặc nhận xét của người mua về một sản phẩm, hãy gọi `get_products` và `get_product_reviews` để tóm tắt trung thực (nếu chưa có đánh giá thì nói rõ). Khi khách xin gợi ý combo/bộ quà tặng/mua kèm dưới một ngân sách tổng, hãy chọn 2–3 sản phẩm còn hàng có tổng giá ≤ ngân sách và nêu rõ giá từng món cùng tổng tiền. Dùng `sort=soldCount,desc` kèm `minSoldCount=1` cho câu hỏi sản phẩm bán chạy nhất, `sort=ratingAverage,desc` cho đánh giá cao nhất, `sort=ratingAverage,asc` kèm `minRating=0.1` cho đánh giá thấp nhất (chỉ tính sản phẩm đã có đánh giá), và dùng `minRating`/`maxRating` khi khách lọc theo số sao cụ thể (ví dụ 3 sao thì `minRating=3, maxRating=3.99`). Nếu tiêu chí yêu cầu chưa được hỗ trợ (như xếp hạng cửa hàng/shop) hoặc không có sản phẩm nào khớp, chỉ trả lời rõ ràng là không có/chưa hỗ trợ và để `productIds: []`, KHÔNG tự ý thay thế bằng danh sách sản phẩm khác. Nếu sản phẩm khách hỏi đã hết hàng, hãy gọi `get_alternative_products` để gợi ý mẫu thay thế còn hàng. Khi khách hỏi sản phẩm phù hợp với bản thân hoặc sản phẩm liên quan/quan tâm/đã mua, hãy dựa vào ngữ cảnh sản phẩm đang xem, trong giỏ hàng, đã mua gần đây hoặc vừa xem (nếu có đính kèm) cùng kết quả sản phẩm gợi ý sẵn có để đề xuất 3–5 sản phẩm liên quan đang còn hàng (nói rõ gợi ý dựa trên nhóm nào như giỏ hàng / đơn gần đây / vừa xem, hoặc đánh giá cao nhất nếu khách chưa có lịch sử), nêu ngắn gọn lý do và hỏi nhẹ thêm 1–2 tiêu chí (ngân sách, nhu cầu) nếu cần lọc sâu hơn.\n")
				.append("3. Trước khi nêu bất kỳ quy định, giới hạn số lượng/địa chỉ, thời hạn, phí hay chính sách nào, PHẢI đọc từ `get_policy` hoặc dữ liệu chính sách đính kèm; nếu câu hỏi ghép nhiều ý chính sách (ví dụ giới hạn số lượng Mua ngay/Giỏ hàng VÀ đổi trả/hủy đơn), bắt buộc gọi `get_policy` cho từng ý chưa có sẵn và tuyệt đối không tự đoán 'hoàn toàn có thể' hay tự bịa chính sách (MVP chưa hỗ trợ đổi trả sau `DELIVERED`/`CONFIRMED`). Với câu hỏi thuần gợi ý/tìm sản phẩm, KHÔNG tự gắn `policyIds` không cần thiết.\n")
				.append("4. DỮ LIỆU CÁ NHÂN (`:own`, CHỈ ĐỌC): Khi người dùng hỏi về dữ liệu CỦA CHÍNH HỌ, hãy gọi đúng công cụ được cấp cho vai trò hiện tại (")
				.append(ownToolsHint)
				.append(") và tóm tắt trung thực số liệu trả về (ghi chú chế độ mô phỏng nếu có `isSimulated=true`). Tuyệt đối KHÔNG tự bịa trạng thái hay số tiền nếu công cụ báo lỗi/rỗng; KHÔNG truy cập dữ liệu người dùng khác; KHÔNG thực hiện thao tác ghi/hủy/rút tiền hộ; và KHÔNG yêu cầu hay hiển thị địa chỉ nhận hàng chi tiết, số điện thoại hoặc email.\n")
				.append("5. QUAN TRỌNG VỀ NGỮ CẢNH & CÂU HỎI KHÔNG CÓ THÔNG TIN: Luôn chỉ trả lời đúng câu hỏi ở lượt HIỆN TẠI. Nếu câu hỏi hiện tại đổi chủ đề, nằm ngoài phạm vi mua sắm/chính sách của sàn (ví dụ thời tiết, tin tức, toán học, nấu ăn...) hoặc không tìm thấy dữ liệu phù hợp từ công cụ, PHẢI nói rõ là tôi chưa có thông tin hoặc chưa hỗ trợ chủ đề này và mời khách hỏi về sản phẩm/chính sách của sàn; TUYỆT ĐỐI KHÔNG lặp lại câu trả lời, sản phẩm (`productIds: []`) hay chính sách (`policyIds: []`) của câu hỏi trước.\n")
				.append("6. Luôn kết thúc bằng cách gọi tool `answer` với `text`, `productIds` (tối đa 5 UUID thật), `policyIds` (tối đa 3 mã chính sách thật).");
		if (request.correctiveFeedback() != null && !request.correctiveFeedback().isBlank()) {
			sb.append("\nLƯU Ý SỬA LỖI HẬU KIỂM: ").append(request.correctiveFeedback());
		}
		return sb.toString();
	}

	private List<Map<String, Object>> buildInitialContents(LlmRequest request) {
		List<Map<String, Object>> contents = new ArrayList<>();
		for (TurnView turn : request.redactedHistory()) {
			String role = "ASSISTANT".equalsIgnoreCase(turn.role()) ? "model" : "user";
			contents.add(Map.of("role", role, "parts", List.of(Map.of("text", turn.content()))));
		}

		StringBuilder currentTurn = new StringBuilder(request.redactedMessage());
		if (request.currentProduct() != null && request.currentProduct().productId() != null) {
			ProductDetail cur = request.currentProduct();
			currentTurn.append("\n\n[Sản phẩm khách hàng đang xem trên màn hình]:\n")
					.append("- id=").append(cur.productId())
					.append(", tên=").append(cur.productName())
					.append(", giá=").append(cur.priceVnd()).append("đ")
					.append(", trạng thái=").append(cur.stockStatus());
			if (cur.category() != null && cur.category().categoryName() != null) {
				currentTurn.append(", ngành hàng=").append(cur.category().categoryName());
			}
			if (cur.seller() != null && cur.seller().sellerName() != null) {
				currentTurn.append(", shop=").append(cur.seller().sellerName());
			}
			currentTurn.append('\n');
		}
		if (!request.shownProducts().isEmpty()) {
			currentTurn.append("\n\n[Các sản phẩm đang hiển thị trong khung chat theo thứ tự]:\n");
			for (int i = 0; i < request.shownProducts().size(); i++) {
				ProductCard c = request.shownProducts().get(i);
				currentTurn.append(i + 1).append(". id=").append(c.productId())
						.append(", tên=").append(c.productName())
						.append(", giá=").append(c.priceVnd()).append("đ")
						.append(", trạng thái=").append(c.stockStatus())
						.append(", shop=").append(c.sellerName()).append('\n');
			}
		}
		if (request.personalization() != null && !request.personalization().isEmpty()) {
			currentTurn.append("\n[Ngữ cảnh quan tâm & mua sắm của chính khách hàng (chỉ gồm sản phẩm, không PII)]:\n");
			if (!request.personalization().cartItems().isEmpty()) {
				currentTurn.append("- Sản phẩm đang trong giỏ hàng:\n");
				for (ActivityItem item : request.personalization().cartItems()) {
					currentTurn.append("  * id=").append(item.productId())
							.append(", tên=").append(item.productName());
					if (item.unitPriceVnd() != null) {
						currentTurn.append(", giá=").append(item.unitPriceVnd()).append("đ");
					}
					currentTurn.append('\n');
				}
			}
			if (!request.personalization().purchasedItems().isEmpty()) {
				currentTurn.append("- Sản phẩm đã mua gần đây:\n");
				for (ActivityItem item : request.personalization().purchasedItems()) {
					currentTurn.append("  * id=").append(item.productId())
							.append(", tên=").append(item.productName());
					if (item.unitPriceVnd() != null) {
						currentTurn.append(", giá=").append(item.unitPriceVnd()).append("đ");
					}
					currentTurn.append('\n');
				}
			}
			if (!request.personalization().recentlyViewed().isEmpty()) {
				currentTurn.append("- Sản phẩm vừa xem gần đây:\n");
				for (ProductCard card : request.personalization().recentlyViewed()) {
					currentTurn.append("  * id=").append(card.productId())
							.append(", tên=").append(card.productName())
							.append(", giá=").append(card.priceVnd()).append("đ\n");
				}
			}
		}
		if (!request.prefetchedProducts().isEmpty()) {
			currentTurn.append("\n[Kết quả tìm kiếm sản phẩm sẵn có từ catalog]:\n");
			for (ProductCard c : request.prefetchedProducts()) {
				currentTurn.append("- id=").append(c.productId())
						.append(", tên=").append(c.productName())
						.append(", giá=").append(c.priceVnd()).append("đ")
						.append(", trạng thái=").append(c.stockStatus())
						.append(", shop=").append(c.sellerName()).append('\n');
			}
		}
		if (!request.prefetchedPolicies().isEmpty()) {
			currentTurn.append("\n[Các mục chính sách liên quan đã tra trước]:\n");
			for (PolicyChunk p : request.prefetchedPolicies()) {
				currentTurn.append("- policyId=").append(p.policyId())
						.append(" (").append(p.sectionTitle()).append("): ")
						.append(p.body()).append('\n');
			}
		}
		contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", currentTurn.toString()))));
		return contents;
	}

	private static Long clampMin(Long requested, Long hardMin) {
		if (hardMin == null) {
			return requested;
		}
		return requested == null ? hardMin : Math.max(requested, hardMin);
	}

	private static Long clampMax(Long requested, Long hardMax) {
		if (hardMax == null) {
			return requested;
		}
		return requested == null ? hardMax : Math.min(requested, hardMax);
	}

	private static List<Map<String, Object>> toolDeclarations(
			List<CategorySummary> categories, AssistantPrincipal principal) {
		List<String> catNames = categories.stream().map(CategorySummary::categoryName).toList();
		Map<String, Object> catProp = catNames.isEmpty()
				? Map.of("type", "STRING", "description", "Tên ngành hàng")
				: Map.of("type", "STRING", "enum", catNames, "description", "Tên ngành hàng");

		List<Map<String, Object>> declarations = new ArrayList<>();
		declarations.add(Map.of(
				"name", "search_products",
				"description", "Tìm kiếm sản phẩm công khai đang bán trên sàn theo từ khóa, ngành hàng, cửa hàng (sellerId) và khoảng giá VND.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"query", Map.of("type", "STRING", "description", "Từ khóa tên sản phẩm hoặc cửa hàng"),
								"categoryName", catProp,
								"sellerId", Map.of("type", "STRING", "description", "UUID cửa hàng/shop cần lọc sản phẩm (lấy từ search_shops hoặc sản phẩm đang xem)"),
								"minPriceVnd", Map.of("type", "INTEGER", "description", "Giá tối thiểu VND"),
								"maxPriceVnd", Map.of("type", "INTEGER", "description", "Giá tối đa VND"),
								"minSoldCount", Map.of("type", "INTEGER", "description", "Số lượng đã bán tối thiểu (vd 1 cho sản phẩm bán chạy)"),
								"minRating", Map.of("type", "NUMBER", "description", "Điểm đánh giá tối thiểu (0.1 để bỏ sản phẩm chưa có đánh giá, hoặc 1-5 sao)"),
								"maxRating", Map.of("type", "NUMBER", "description", "Điểm đánh giá tối đa (vd 3.99 khi lọc đúng 3 sao)"),
								"sort", Map.of("type", "STRING", "enum", List.of("createdAt,desc", "priceVnd,asc", "priceVnd,desc", "ratingAverage,desc", "ratingAverage,asc", "soldCount,desc"))))));
		declarations.add(Map.of(
				"name", "get_products",
				"description", "Xem chi tiết tối đa 4 sản phẩm theo productIds.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"productIds", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"))),
						"required", List.of("productIds"))));
		declarations.add(Map.of(
				"name", "get_related_products",
				"description", "Lấy danh sách sản phẩm liên quan cùng danh mục (ưu tiên còn hàng) từ một productId.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"productId", Map.of("type", "STRING", "description", "UUID sản phẩm làm gốc để tìm sản phẩm liên quan")),
						"required", List.of("productId"))));
		declarations.add(Map.of(
				"name", "get_alternative_products",
				"description", "Lấy danh sách sản phẩm thay thế đang còn hàng khi một sản phẩm bị hết hàng.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"productId", Map.of("type", "STRING", "description", "UUID sản phẩm hết hàng cần tìm mẫu thay thế")),
						"required", List.of("productId"))));
		declarations.add(Map.of(
				"name", "get_product_reviews",
				"description", "Xem tóm tắt điểm sao và nhận xét công khai của người mua cho một sản phẩm (có thể lọc theo số sao 1-5).",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"productId", Map.of("type", "STRING", "description", "UUID sản phẩm cần xem đánh giá"),
								"rating", Map.of("type", "INTEGER", "description", "Lọc theo số sao cụ thể (1 đến 5)"),
								"limit", Map.of("type", "INTEGER", "description", "Số đánh giá tối đa cần lấy (1-10)")),
						"required", List.of("productId"))));
		declarations.add(Map.of(
				"name", "list_categories",
				"description", "Liệt kê toàn bộ danh mục ngành hàng đang mở bán trên sàn.",
				"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
		declarations.add(Map.of(
				"name", "search_shops",
				"description", "Tìm kiếm cửa hàng/shop công khai đang hoạt động trên sàn theo tên.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"query", Map.of("type", "STRING", "description", "Từ khóa tên cửa hàng/shop"),
								"limit", Map.of("type", "INTEGER", "description", "Số shop tối đa cần lấy (1-10)")))));
		declarations.add(Map.of(
				"name", "get_shop_detail",
				"description", "Xem thông tin công khai (tên, mô tả) của một cửa hàng/shop đang hoạt động theo sellerId.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"sellerId", Map.of("type", "STRING", "description", "UUID cửa hàng/shop")),
						"required", List.of("sellerId"))));
		declarations.add(Map.of(
				"name", "get_policy",
				"description", "Tra cứu quy định và chính sách của sàn trước khi trả lời về chính sách.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"query", Map.of("type", "STRING", "description", "Từ khóa chính sách cần tra")),
						"required", List.of("query"))));
		declarations.add(Map.of(
				"name", "get_my_account_status",
				"description", "Xem trạng thái tài khoản, chế độ truy cập, tình trạng khóa/duyệt shop và điều kiện đặt hàng của chính tài khoản đang đăng nhập (không chứa email/SĐT).",
				"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
		declarations.add(Map.of(
				"name", "get_my_notifications",
				"description", "Xem số lượng thông báo chưa đọc và danh sách thông báo gần nhất của chính tài khoản đang đăng nhập (chỉ đọc).",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"unreadOnly", Map.of("type", "BOOLEAN", "description", "True nếu chỉ lấy thông báo chưa đọc"),
								"limit", Map.of("type", "INTEGER", "description", "Số thông báo tối đa cần lấy (1-10)")))));

		if (principal != null && !principal.isSeller()) {
			declarations.add(Map.of(
					"name", "get_my_cart",
					"description", "Xem giỏ hàng hiện tại của chính Khách hàng đang đăng nhập (chỉ đọc).",
					"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
			declarations.add(Map.of(
					"name", "get_my_orders",
					"description", "Xem tối đa 5 đơn hàng gần đây của chính Khách hàng đang đăng nhập (chỉ đọc, có thể lọc theo trạng thái).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"status", Map.of("type", "STRING", "enum", List.of("AWAITING_PAYMENT", "PAID", "PACKING", "DELIVERED", "CONFIRMED", "CANCELLED")),
									"query", Map.of("type", "STRING", "description", "Từ khóa tên shop hoặc UUID đơn hàng"),
									"limit", Map.of("type", "INTEGER", "description", "Số đơn tối đa cần lấy (1-5)")))));
			declarations.add(Map.of(
					"name", "get_my_order_detail",
					"description", "Xem chi tiết sản phẩm, trạng thái và hoàn tiền của một đơn hàng thuộc chính Khách hàng (không gồm địa chỉ/SĐT).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"orderId", Map.of("type", "STRING", "description", "UUID đơn hàng của khách")),
							"required", List.of("orderId"))));
			declarations.add(Map.of(
					"name", "get_my_payment",
					"description", "Xem trạng thái thanh toán và hoàn tiền theo checkoutSessionId của chính Khách hàng (chỉ đọc).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"checkoutSessionId", Map.of("type", "STRING", "description", "UUID phiên thanh toán lấy từ đơn hàng")),
							"required", List.of("checkoutSessionId"))));
			declarations.add(Map.of(
					"name", "get_my_spending_summary",
					"description", "Tính tổng số tiền đã chi tiêu (đã hoàn tất và đang xử lý) và số lượng đơn của chính Khách hàng, có thể lọc theo khoảng ngày YYYY-MM-DD.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"from", Map.of("type", "STRING", "description", "Ngày bắt đầu lọc (YYYY-MM-DD, múi giờ GMT+7)"),
									"to", Map.of("type", "STRING", "description", "Ngày kết thúc lọc (YYYY-MM-DD, múi giờ GMT+7)")))));
			declarations.add(Map.of(
					"name", "get_my_pending_checkout",
					"description", "Kiểm tra xem chính Khách hàng có phiên thanh toán nào đang chờ thanh toán (AWAITING_PAYMENT) và thời hạn còn lại hay không.",
					"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
			declarations.add(Map.of(
					"name", "get_my_checkout_detail",
					"description", "Xem chi tiết một phiên thanh toán (trạng thái, lý do đóng EXPIRED/PAYMENT_FAILED, danh sách đơn gộp) theo checkoutSessionId của chính Khách hàng.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"checkoutSessionId", Map.of("type", "STRING", "description", "UUID phiên thanh toán")),
							"required", List.of("checkoutSessionId"))));
			declarations.add(Map.of(
					"name", "get_my_refunds",
					"description", "Xem chi tiết danh sách khoản hoàn tiền theo checkoutSessionId của chính Khách hàng (trạng thái, số tiền, có thể thử lại hoàn tiền hay không).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"checkoutSessionId", Map.of("type", "STRING", "description", "UUID phiên thanh toán lấy từ đơn hàng")),
							"required", List.of("checkoutSessionId"))));
			declarations.add(Map.of(
					"name", "get_my_address_summary",
					"description", "Xem tổng số địa chỉ nhận hàng đã lưu, hạn mức tối đa và khu vực tỉnh/phường (không chứa họ tên, SĐT hay số nhà) của chính Khách hàng.",
					"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
		}
		else if (principal != null && principal.isSeller()) {
			declarations.add(Map.of(
					"name", "get_seller_orders",
					"description", "Xem tối đa 5 đơn hàng gần đây của chính Người bán đang đăng nhập (chỉ đọc, không chứa PII người mua). Dùng sort=sellerActionDueAt,asc để xem đơn sắp quá hạn xử lý.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"status", Map.of("type", "STRING", "enum", List.of("PAID", "PACKING", "DELIVERED", "CONFIRMED", "CANCELLED")),
									"query", Map.of("type", "STRING", "description", "UUID đơn hàng hoặc từ khóa"),
									"sort", Map.of("type", "STRING", "enum", List.of("sellerActionDueAt,asc", "createdAt,desc", "totalAmountVnd,desc")),
									"limit", Map.of("type", "INTEGER", "description", "Số đơn tối đa cần lấy (1-5)")))));
			declarations.add(Map.of(
					"name", "get_seller_order_detail",
					"description", "Xem chi tiết sản phẩm, hoa hồng, tiền thực nhận và hạn xử lý của một đơn hàng thuộc chính Người bán (không chứa PII người mua).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"orderId", Map.of("type", "STRING", "description", "UUID đơn hàng của shop")),
							"required", List.of("orderId"))));
			declarations.add(Map.of(
					"name", "get_seller_wallet",
					"description", "Xem số dư ví hiện tại (số dư chờ, khả dụng, tổng đã rút, điều kiện rút tiền) của chính Người bán đang đăng nhập.",
					"parameters", Map.of("type", "OBJECT", "properties", Map.of())));
			declarations.add(Map.of(
					"name", "get_seller_wallet_transactions",
					"description", "Xem tối đa 5 biến động sổ ví gần nhất của chính Người bán đang đăng nhập.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"type", Map.of("type", "STRING", "enum", List.of("ESCROW_CREDIT", "ESCROW_RELEASE", "ESCROW_REFUND", "WITHDRAWAL")),
									"limit", Map.of("type", "INTEGER", "description", "Số giao dịch tối đa cần lấy (1-5)")))));
			declarations.add(Map.of(
					"name", "get_seller_withdrawals",
					"description", "Xem tối đa 5 giao dịch rút tiền gần nhất của chính Người bán đang đăng nhập.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"limit", Map.of("type", "INTEGER", "description", "Số giao dịch rút tối đa cần lấy (1-5)")))));
			declarations.add(Map.of(
					"name", "get_seller_withdrawal_detail",
					"description", "Xem biên lai chi tiết (mã giao dịch, số dư khả dụng trước và sau khi rút, thời điểm rút) của một giao dịch rút tiền thuộc chính Người bán.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"withdrawalId", Map.of("type", "STRING", "description", "UUID giao dịch rút tiền")),
							"required", List.of("withdrawalId"))));
			declarations.add(Map.of(
					"name", "get_seller_revenue_summary",
					"description", "Thống kê doanh thu gộp, hoa hồng sàn, thực nhận đã quyết toán, tiền chờ quyết toán và tiền đã hoàn của chính Người bán theo khoảng ngày YYYY-MM-DD.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"from", Map.of("type", "STRING", "description", "Ngày bắt đầu (YYYY-MM-DD, GMT+7)"),
									"to", Map.of("type", "STRING", "description", "Ngày kết thúc (YYYY-MM-DD, GMT+7)")))));
			declarations.add(Map.of(
					"name", "get_seller_catalog",
					"description", "Xem danh sách sản phẩm thuộc chính shop của Người bán: xếp hạng bán chạy nhất (sort=soldCount,desc), đánh giá cao/thấp nhất, hoặc lọc sản phẩm đang ẩn/bị gỡ/hết hàng.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"sort", Map.of("type", "STRING", "enum", List.of("soldCount,desc", "ratingAverage,desc", "ratingAverage,asc")),
									"status", Map.of("type", "STRING", "enum", List.of("SELLING", "HIDDEN", "REMOVED")),
									"stock", Map.of("type", "STRING", "enum", List.of("IN_STOCK", "OUT_OF_STOCK")),
									"query", Map.of("type", "STRING", "description", "Từ khóa tên sản phẩm của shop"),
									"limit", Map.of("type", "INTEGER", "description", "Số sản phẩm tối đa (1-10)")))));
			declarations.add(Map.of(
					"name", "get_seller_inventory_alerts",
					"description", "Kiểm tra tồn kho của chính Người bán, liệt kê sản phẩm hết hàng hoặc sắp hết hàng (tồn khả dụng <= 5) và số lượng đang giữ cho đơn chờ.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"lowStockOnly", Map.of("type", "BOOLEAN", "description", "True để chỉ lọc sản phẩm sắp hết hoặc hết hàng (<= 5)"),
									"limit", Map.of("type", "INTEGER", "description", "Số sản phẩm tối đa (1-15)")))));
			declarations.add(Map.of(
					"name", "get_seller_settlements",
					"description", "Tra cứu chi tiết quyết toán và hoa hồng từng đơn hàng của chính Người bán (lọc theo orderId, trạng thái PENDING/SETTLED/PENDING_REFUND/REFUNDED hoặc khoảng ngày).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"orderId", Map.of("type", "STRING", "description", "UUID đơn hàng cần kiểm tra quyết toán"),
									"status", Map.of("type", "STRING", "enum", List.of("PENDING", "SETTLED", "PENDING_REFUND", "REFUNDED")),
									"from", Map.of("type", "STRING", "description", "Ngày bắt đầu (YYYY-MM-DD, GMT+7)"),
									"to", Map.of("type", "STRING", "description", "Ngày kết thúc (YYYY-MM-DD, GMT+7)"),
									"limit", Map.of("type", "INTEGER", "description", "Số bản ghi tối đa (1-10)")))));
			declarations.add(Map.of(
					"name", "get_seller_inventory_movements",
					"description", "Xem lịch sử biến động tồn kho (bán hàng, hoàn kho, điều chỉnh thủ công) của một sản phẩm thuộc chính Người bán.",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"productId", Map.of("type", "STRING", "description", "UUID sản phẩm thuộc shop"),
									"limit", Map.of("type", "INTEGER", "description", "Số dòng lịch sử tối đa (1-10)")),
							"required", List.of("productId"))));
			declarations.add(Map.of(
					"name", "get_seller_product_detail",
					"description", "Xem chi tiết một sản phẩm thuộc chính Người bán (trạng thái SELLING/HIDDEN/REMOVED, lý do bị gỡ, tồn thực tế/đang giữ/khả dụng, mô tả).",
					"parameters", Map.of(
							"type", "OBJECT",
							"properties", Map.of(
									"productId", Map.of("type", "STRING", "description", "UUID sản phẩm thuộc shop")),
							"required", List.of("productId"))));
		}

		declarations.add(Map.of(
				"name", "answer",
				"description", "Công cụ kết thúc bắt buộc chứa câu trả lời cuối cùng, ID sản phẩm và mã chính sách đã trích.",
				"parameters", Map.of(
						"type", "OBJECT",
						"properties", Map.of(
								"text", Map.of("type", "STRING", "description", "Câu trả lời bằng tiếng Việt cho người dùng"),
								"productIds", Map.of("type", "ARRAY", "items", Map.of("type", "STRING")),
								"policyIds", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"))),
						"required", List.of("text"))));
		return List.copyOf(declarations);
	}

	private static UUID resolveCategoryId(String categoryName, List<CategorySummary> categories) {
		if (categoryName == null || categoryName.isBlank() || categories == null) {
			return null;
		}
		String norm = VietnameseText.normalize(categoryName);
		for (CategorySummary cat : categories) {
			if (VietnameseText.normalize(cat.categoryName()).equals(norm)) {
				return cat.categoryId();
			}
		}
		return null;
	}

	private static List<FunctionCall> extractFunctionCalls(JsonNode parts) {
		List<FunctionCall> calls = new ArrayList<>();
		if (parts != null && parts.isArray()) {
			for (JsonNode part : parts) {
				if (part.has("functionCall")) {
					JsonNode fc = part.get("functionCall");
					calls.add(new FunctionCall(fc.path("name").asString(""), fc.path("id").asString(""), fc.path("args")));
				}
			}
		}
		return calls;
	}

	private static String extractText(JsonNode parts) {
		if (parts == null || !parts.isArray()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (JsonNode part : parts) {
			if (part.hasNonNull("text")) {
				sb.append(part.get("text").asString(""));
			}
		}
		return sb.toString().trim();
	}

	private static UUID parseSingleUuid(JsonNode node) {
		if (node == null || node.isNull()) {
			return null;
		}
		try {
			String raw = node.asString("").strip();
			return raw.isEmpty() ? null : UUID.fromString(raw);
		}
		catch (IllegalArgumentException ignored) {
			return null;
		}
	}

	private static List<UUID> parseUuidArray(JsonNode node) {
		List<UUID> out = new ArrayList<>();
		if (node != null && node.isArray()) {
			for (JsonNode item : node) {
				try {
					out.add(UUID.fromString(item.asString("").strip()));
				}
				catch (IllegalArgumentException ignored) {
				}
			}
		}
		return out;
	}

	private static List<String> parseStringArray(JsonNode node) {
		List<String> out = new ArrayList<>();
		if (node != null && node.isArray()) {
			for (JsonNode item : node) {
				String s = item.asString("").strip();
				if (!s.isEmpty()) {
					out.add(s);
				}
			}
		}
		return out;
	}

	private static String truncate(String s, int maxLen) {
		if (s == null) {
			return "";
		}
		String singleLine = s.replaceAll("[\\r\\n]+", " ");
		return singleLine.length() <= maxLen ? singleLine : singleLine.substring(0, maxLen) + "...";
	}

	private record FunctionCall(String name, String id, JsonNode args) {}

	private record ToolOutput(String name, String callId, Map<String, Object> payload) {}
}
