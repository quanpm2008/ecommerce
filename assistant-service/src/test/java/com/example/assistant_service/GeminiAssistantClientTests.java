package com.example.assistant_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.assistant_service.client.OwnAccountDataClient;
import com.example.assistant_service.client.ProductCatalogClient;
import com.example.assistant_service.config.AssistantProperties;
import com.example.assistant_service.knowledge.KnowledgeLoader;
import com.example.assistant_service.knowledge.PolicyBm25Index;
import com.example.assistant_service.llm.AssistantLlmClient.LlmRequest;
import com.example.assistant_service.llm.AssistantLlmClient.LlmResult;
import com.example.assistant_service.llm.GeminiAssistantClient;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GeminiAssistantClientTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private HttpServer productServer;
	private HttpServer geminiServer;

	@AfterEach
	void tearDown() {
		if (productServer != null) {
			productServer.stop(0);
		}
		if (geminiServer != null) {
			geminiServer.stop(0);
		}
	}

	@Test
	void clampsPriceConstraintExecutesToolsInParallelAndResolvesAnswer() throws Exception {
		UUID prodId = UUID.randomUUID();
		AtomicReference<String> observedProductQuery = new AtomicReference<>();
		AtomicReference<String> observedAuthHeader = new AtomicReference<>();

		productServer = startServer(exchange -> {
			observedProductQuery.set(exchange.getRequestURI().getRawQuery());
			observedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
			String body = """
					{"data":[{"productId":"%s","productName":"Laptop Dell 14","priceVnd":14500000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}],"meta":{}}
					""".formatted(prodId, UUID.randomUUID());
			return new HttpReply(200, body);
		});

		AtomicInteger geminiRounds = new AtomicInteger(0);
		AtomicReference<String> firstRequestBody = new AtomicReference<>();
		AtomicReference<String> secondRequestBody = new AtomicReference<>();
		AtomicReference<String> apiKeyHeader = new AtomicReference<>();

		geminiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		geminiServer.createContext("/v1beta/models/", exchange -> {
			String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
			int round = geminiRounds.incrementAndGet();
			String reply;
			if (round == 1) {
				firstRequestBody.set(reqBody);
				// Model attempts to ask for maxPriceVnd = 30000000 despite user constraint 15000000
				reply = """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"call_1","name":"search_products","args":{"query":"laptop","maxPriceVnd":30000000}},"thoughtSignature":"sig_abc_1"},
						  {"functionCall":{"id":"call_2","name":"get_policy","args":{"query":"hủy đơn khi đã thanh toán"}},"thoughtSignature":"sig_abc_2"}
						]}}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":35}}
						""";
			}
			else {
				secondRequestBody.set(reqBody);
				reply = """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"call_3","name":"answer","args":{"text":"Gợi ý **Laptop Dell 14** phù hợp dưới 15 triệu. Bạn chỉ hủy được khi đơn còn `PAID`.","productIds":["%s"],"policyIds":["04-thanh-toan-giao-nhan-huy-don#muc-4"]}}}
						]}}],"usageMetadata":{"promptTokenCount":240,"candidatesTokenCount":45}}
						""".formatted(prodId);
			}
			byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var out = exchange.getResponseBody()) {
				out.write(bytes);
			}
			exchange.close();
		});
		geminiServer.start();

		AssistantProperties props = defaultProps(
				"http://127.0.0.1:" + productServer.getAddress().getPort(),
				"http://127.0.0.1:" + geminiServer.getAddress().getPort());

		KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
		PolicyBm25Index bm25 = new PolicyBm25Index(loader);
		ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
		OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			GeminiAssistantClient client = new GeminiAssistantClient(
					RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);

			AssistantPrincipal principal = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "user-jwt-123");
			ParsedQuery hints = new ParsedQuery("laptop", null, null, null, 15_000_000L, "createdAt,desc", true, true);
			LlmRequest request = new LlmRequest(
					principal, "req-1", "tư vấn laptop dưới 15 triệu và hủy đơn", List.of(), null, List.of(), List.of(),
					hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null);

			LlmResult result = client.generateAnswer(request);

			assertThat(result.success()).isTrue();
			assertThat(result.claimedProductIds()).containsExactly(prodId);
			assertThat(result.claimedPolicyIds()).containsExactly("04-thanh-toan-giao-nhan-huy-don#muc-4");
			assertThat(result.seenProductsById()).containsKey(prodId);
			assertThat(result.seenPoliciesById()).containsKey("04-thanh-toan-giao-nhan-huy-don#muc-4");
			assertThat(result.inputTokens()).isEqualTo(360);
			assertThat(result.outputTokens()).isEqualTo(80);

			assertThat(apiKeyHeader.get()).isEqualTo("test-gemini-key");
			assertThat(observedAuthHeader.get()).isEqualTo("Bearer user-jwt-123");
			assertThat(observedProductQuery.get()).contains("maxPriceVnd=15000000");

			JsonNode sentPayload = JSON.readTree(firstRequestBody.get());
			assertThat(sentPayload.at("/generationConfig/thinkingConfig/thinkingLevel").asString()).isEqualTo("minimal");
			assertThat(sentPayload.at("/tools/0/functionDeclarations/0/parameters/properties/sort/enum").toString())
					.contains("ratingAverage,desc");

			JsonNode round2Payload = JSON.readTree(secondRequestBody.get());
			assertThat(round2Payload.at("/contents/1/parts/0/thoughtSignature").asString()).isEqualTo("sig_abc_1");
			assertThat(round2Payload.at("/contents/2/parts/0/functionResponse/id").asString()).isEqualTo("call_1");
		}
	}

	@Test
	void retriesSingleTransient503WhenDeadlinePermits() throws Exception {
		productServer = startServer(exchange -> new HttpReply(200, "{\"data\":[],\"meta\":{}}"));
		AtomicInteger calls = new AtomicInteger(0);
		geminiServer = startServer(exchange -> {
			if (calls.incrementAndGet() == 1) {
				return new HttpReply(503, "{\"error\":{\"code\":503,\"status\":\"UNAVAILABLE\"}}");
			}
			return new HttpReply(200, """
					{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
					  {"functionCall":{"id":"call_1","name":"answer","args":{"text":"Đã trả lời sau khi thử lại."}}}
					]}}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":12}}
					""");
		});

		AssistantProperties props = defaultProps(
				"http://127.0.0.1:" + productServer.getAddress().getPort(),
				"http://127.0.0.1:" + geminiServer.getAddress().getPort());
		KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
		PolicyBm25Index bm25 = new PolicyBm25Index(loader);
		ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
		OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			GeminiAssistantClient client = new GeminiAssistantClient(
					RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);
			AssistantPrincipal principal = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "user-jwt");
			ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
			LlmRequest request = new LlmRequest(
					principal, "req-retry", "chính sách sàn", List.of(), null, List.of(), List.of(),
					hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null);

			LlmResult result = client.generateAnswer(request);

			assertThat(result.success()).isTrue();
			assertThat(result.answerText()).contains("Đã trả lời sau khi thử lại");
			assertThat(calls.get()).isEqualTo(2);
		}
	}

	@Test
	void executesRelatedAndAlternativeToolsWithCurrentProductContext() throws Exception {
		UUID viewedId = UUID.randomUUID();
		UUID relatedId = UUID.randomUUID();
		UUID altId = UUID.randomUUID();
		AtomicReference<String> firstPayload = new AtomicReference<>();

		productServer = startServer(exchange -> {
			String path = exchange.getRequestURI().getPath();
			if (path.endsWith("/related")) {
				return new HttpReply(200, """
						{"data":[{"productId":"%s","productName":"Chuột không dây Pro","priceVnd":450000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}]}
						""".formatted(relatedId, UUID.randomUUID()));
			}
			if (path.endsWith("/alternatives")) {
				return new HttpReply(200, """
						{"data":[{"productId":"%s","productName":"Bàn phím cơ Lite","priceVnd":790000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}]}
						""".formatted(altId, UUID.randomUUID()));
			}
			return new HttpReply(200, "{\"data\":[],\"meta\":{}}");
		});

		AtomicInteger round = new AtomicInteger(0);
		geminiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		geminiServer.createContext("/v1beta/models/", exchange -> {
			String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			int r = round.incrementAndGet();
			String reply;
			if (r == 1) {
				firstPayload.set(reqBody);
				reply = """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"c1","name":"get_related_products","args":{"productId":"%s"}}},
						  {"functionCall":{"id":"c2","name":"get_alternative_products","args":{"productId":"%s"}}}
						]}}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":25}}
						""".formatted(viewedId, viewedId);
			}
			else {
				reply = """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"c3","name":"answer","args":{"text":"Gợi ý sản phẩm liên quan và thay thế đang còn hàng cho bạn:","productIds":["%s","%s"],"policyIds":[]}}}
						]}}],"usageMetadata":{"promptTokenCount":180,"candidatesTokenCount":30}}
						""".formatted(relatedId, altId);
			}
			byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var out = exchange.getResponseBody()) {
				out.write(bytes);
			}
			exchange.close();
		});
		geminiServer.start();

		AssistantProperties props = defaultProps(
				"http://127.0.0.1:" + productServer.getAddress().getPort(),
				"http://127.0.0.1:" + geminiServer.getAddress().getPort());
		KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
		PolicyBm25Index bm25 = new PolicyBm25Index(loader);
		ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
		OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			GeminiAssistantClient client = new GeminiAssistantClient(
					RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);
			AssistantPrincipal principal = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "user-jwt");
			ProductCatalogClient.ProductDetail viewed = new ProductCatalogClient.ProductDetail(
					viewedId, "Laptop Gaming X", 18_000_000L, null, 4.9, 12L, "OUT_OF_STOCK",
					"Mô tả", new ProductCatalogClient.CategoryRef(UUID.randomUUID(), "Máy tính & Thiết bị điện tử"),
					0, 99, new ProductCatalogClient.SellerRef(UUID.randomUUID(), "TechShop"));
			ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
			LlmRequest request = new LlmRequest(
					principal, "req-rel", "có sản phẩm nào liên quan phù hợp với tôi không?", List.of(), viewed, List.of(), List.of(),
					hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null);

			LlmResult result = client.generateAnswer(request);

			assertThat(result.success()).isTrue();
			assertThat(result.claimedProductIds()).containsExactly(relatedId, altId);
			assertThat(result.seenProductsById()).containsKeys(viewedId, relatedId, altId);
			assertThat(firstPayload.get()).contains("Sản phẩm khách hàng đang xem trên màn hình").contains("Laptop Gaming X");
			assertThat(firstPayload.get()).contains("get_related_products").contains("get_alternative_products");
		}
	}

	@Test
	void enforcesRoleScopedOwnToolsStripsPiiAndRejectsCrossRoleCalls() throws Exception {
		UUID orderId = UUID.randomUUID();
		UUID checkoutId = UUID.randomUUID();
		AtomicInteger cartHits = new AtomicInteger(0);
		AtomicInteger financeHits = new AtomicInteger(0);
		AtomicReference<String> orderAuth = new AtomicReference<>();
		AtomicReference<String> paymentAuth = new AtomicReference<>();
		AtomicReference<String> financeAuth = new AtomicReference<>();

		HttpServer cartServer = startServer(exchange -> {
			cartHits.incrementAndGet();
			return new HttpReply(200, "{\"data\":{\"groups\":[]}}");
		});
		HttpServer orderServer = startServer(exchange -> {
			orderAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
			return new HttpReply(200, """
					{"data":{"orderId":"%s","checkoutSessionId":"%s","status":"DELIVERED","totalAmountVnd":450000,
					"items":[{"productId":"%s","productName":"Tai nghe USB-C","unitPriceVnd":450000,"quantity":1}],
					"shippingAddress":{"recipientName":"Secret Buyer","recipientPhone":"0909888777","addressDetail":"99 Private Ave"}}}
					""".formatted(orderId, checkoutId, UUID.randomUUID()));
		});
		HttpServer paymentServer = startServer(exchange -> {
			paymentAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
			return new HttpReply(200, """
					{"data":{"paymentId":"%s","checkoutSessionId":"%s","amountVnd":450000,"currency":"VND",
					"status":"SUCCESS","refundedAmountVnd":0,"refundState":"NONE","isSimulated":true,
					"paymentUrl":"https://internal-secret-pay-link.local/pay/123"}}
					""".formatted(UUID.randomUUID(), checkoutId));
		});
		HttpServer financeServer = startServer(exchange -> {
			financeHits.incrementAndGet();
			financeAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
			if (exchange.getRequestURI().getPath().endsWith("/withdrawals")) {
				return new HttpReply(200, """
						{"data":[{"withdrawalCode":"WD-2026-001","amountVnd":200000,"status":"SUCCESS","isSimulated":true}],"meta":{"totalItems":1}}
						""");
			}
			return new HttpReply(200, """
					{"data":{"pendingBalanceVnd":350000,"availableBalanceVnd":1250000,"totalWithdrawnVnd":200000,
					"minWithdrawalVnd":10000,"canWithdraw":true,"isFrozen":false,"isSimulated":true}}
					""");
		});

		try {
			// 1. CUSTOMER flow: declares get_my_*, hides get_seller_*, strips shippingAddress & paymentUrl, blocks cross-role get_seller_wallet
			AtomicInteger custRound = new AtomicInteger(0);
			AtomicReference<String> custRound1Payload = new AtomicReference<>();
			AtomicReference<String> custRound2Payload = new AtomicReference<>();
			geminiServer = startServer(exchange -> {
				String body = readBody(exchange);
				if (custRound.incrementAndGet() == 1) {
					custRound1Payload.set(body);
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"o1","name":"get_my_order_detail","args":{"orderId":"%s"}}},
							  {"functionCall":{"id":"p1","name":"get_my_payment","args":{"checkoutSessionId":"%s"}}},
							  {"functionCall":{"id":"x1","name":"get_seller_wallet","args":{}}}
							]}}],"usageMetadata":{"promptTokenCount":90,"candidatesTokenCount":30}}
							""".formatted(orderId, checkoutId));
				}
				custRound2Payload.set(body);
				return new HttpReply(200, """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"a1","name":"answer","args":{"text":"Đơn hàng của bạn đang ở trạng thái DELIVERED và đã thanh toán thành công (mô phỏng).","productIds":[],"policyIds":[]}}}
						]}}],"usageMetadata":{"promptTokenCount":140,"candidatesTokenCount":25}}
						""");
			});

			AssistantProperties props = new AssistantProperties(
					new AssistantProperties.Clients(
							"",
							"http://127.0.0.1:" + orderServer.getAddress().getPort(),
							"http://127.0.0.1:" + cartServer.getAddress().getPort(),
							"http://127.0.0.1:" + orderServer.getAddress().getPort(),
							"http://127.0.0.1:" + paymentServer.getAddress().getPort(),
							"http://127.0.0.1:" + financeServer.getAddress().getPort(),
							"",
							1000, 1500, 2000, 1500),
					new AssistantProperties.Internal("service-token-0123456789abcdef012345"),
					new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
							"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
					new AssistantProperties.Limits(500, 6, 1000, 10, 10, 30, Duration.ZERO, Duration.ofSeconds(5), 50, 200),
					new AssistantProperties.Knowledge(""));
			KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
			PolicyBm25Index bm25 = new PolicyBm25Index(loader);
			ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
			OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

			try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
				GeminiAssistantClient client = new GeminiAssistantClient(
						RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);

				AssistantPrincipal customer = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "cust-jwt");
				ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
				LlmResult custRes = client.generateAnswer(new LlmRequest(
						customer, "req-own-1", "kiểm tra đơn hàng của tôi", List.of(), null, List.of(), List.of(),
						hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(custRes.success()).isTrue();
				assertThat(custRes.ownDataToolCalled()).isTrue();
				assertThat(orderAuth.get()).isEqualTo("Bearer cust-jwt");
				assertThat(paymentAuth.get()).isEqualTo("Bearer cust-jwt");
				assertThat(financeHits.get()).isZero();
				assertThat(custRound1Payload.get())
						.contains("get_my_cart", "get_my_orders", "get_my_order_detail", "get_my_payment")
						.doesNotContain("get_seller_wallet", "get_seller_orders", "get_seller_withdrawals");
				assertThat(custRound2Payload.get())
						.contains("Tai nghe USB-C")
						.contains("forbidden_role")
						.doesNotContain("Secret Buyer")
						.doesNotContain("0909888777")
						.doesNotContain("99 Private Ave")
						.doesNotContain("internal-secret-pay-link.local");

				// 2. SELLER flow: declares get_seller_*, hides get_my_*, blocks cross-role get_my_cart
				geminiServer.stop(0);
				AtomicInteger sellerRound = new AtomicInteger(0);
				AtomicReference<String> sellerRound1Payload = new AtomicReference<>();
				AtomicReference<String> sellerRound2Payload = new AtomicReference<>();
				geminiServer = startServer(exchange -> {
					String body = readBody(exchange);
					if (sellerRound.incrementAndGet() == 1) {
						sellerRound1Payload.set(body);
						return new HttpReply(200, """
								{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
								  {"functionCall":{"id":"w1","name":"get_seller_wallet","args":{}}},
								  {"functionCall":{"id":"w2","name":"get_seller_withdrawals","args":{"limit":3}}},
								  {"functionCall":{"id":"x2","name":"get_my_cart","args":{}}}
								]}}],"usageMetadata":{"promptTokenCount":95,"candidatesTokenCount":30}}
								""");
					}
					sellerRound2Payload.set(body);
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"a2","name":"answer","args":{"text":"Số dư khả dụng của bạn là 1.250.000đ (mô phỏng).","productIds":[],"policyIds":[]}}}
							]}}],"usageMetadata":{"promptTokenCount":150,"candidatesTokenCount":25}}
							""");
				});

				AssistantProperties sellerProps = new AssistantProperties(
						props.clients(),
						props.internal(),
						new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
								"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
						props.limits(),
						props.knowledge());
				GeminiAssistantClient sellerClient = new GeminiAssistantClient(
						RestClient.builder(), sellerProps, catalog, ownData, bm25, executor, JSON);

				AssistantPrincipal seller = new AssistantPrincipal(UUID.randomUUID(), "SELLER", "ACTIVE", "seller-jwt");
				LlmResult sellerRes = sellerClient.generateAnswer(new LlmRequest(
						seller, "req-own-2", "xem số dư ví của tôi", List.of(), null, List.of(), List.of(),
						hints, List.of(), List.of(), Set.of("PUBLIC", "SELLER"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(sellerRes.success()).isTrue();
				assertThat(sellerRes.ownDataToolCalled()).isTrue();
				assertThat(financeAuth.get()).isEqualTo("Bearer seller-jwt");
				assertThat(financeHits.get()).isEqualTo(2);
				assertThat(cartHits.get()).isZero();
				assertThat(sellerRound1Payload.get())
						.contains("get_seller_orders", "get_seller_wallet", "get_seller_wallet_transactions", "get_seller_withdrawals")
						.doesNotContain("get_my_cart", "get_my_orders", "get_my_payment");
				assertThat(sellerRound2Payload.get())
						.contains("1250000")
						.contains("WD-2026-001")
						.contains("forbidden_role");
			}
		}
		finally {
			cartServer.stop(0);
			orderServer.stop(0);
			paymentServer.stop(0);
			financeServer.stop(0);
		}
	}

	@Test
	void executesNewCustomerAndSellerBehavioralToolsWithExactMathPiiStripAndRoleIsolation() throws Exception {
		UUID sellerId = UUID.randomUUID();
		UUID prodId = UUID.randomUUID();
		UUID orderId = UUID.randomUUID();
		UUID checkoutId = UUID.randomUUID();
		AtomicInteger sellerEndpointHitsByCustomer = new AtomicInteger(0);
		AtomicInteger customerEndpointHitsBySeller = new AtomicInteger(0);
		AtomicReference<String> observedCatalogQuery = new AtomicReference<>();

		HttpServer productMock = startServer(exchange -> {
			String path = exchange.getRequestURI().getPath();
			if (path.endsWith("/reviews")) {
				return new HttpReply(200, """
						{"data":[{"reviewId":"%s","rating":5,"content":"Pin rất trâu, giao nhanh","reviewerDisplayName":"Ng*** An","createdAt":"2026-12-01T10:00:00Z"}],
						"meta":{"page":1,"size":5,"totalItems":1,"totalPages":1},
						"summary":{"ratingAverage":4.8,"ratingCount":12,"countByStar":{"5":10,"4":2}}}
						""".formatted(UUID.randomUUID()));
			}
			if (path.startsWith("/api/v1/seller/products")) {
				return new HttpReply(200, """
						{"data":[{"productId":"%s","productName":"Sản phẩm ẩn 1","priceVnd":150000,"status":"HIDDEN","onHandQuantity":10,"reservedQuantity":0,"availableQuantity":10}],
						"meta":{"page":1,"size":10,"totalItems":1,"totalPages":1}}
						""".formatted(UUID.randomUUID()));
			}
			observedCatalogQuery.set(exchange.getRequestURI().getRawQuery());
			return new HttpReply(200, """
					{"data":[{"productId":"%s","productName":"Top Shop Product","priceVnd":299000,"soldCount":25,"ratingAverage":4.9,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"My Shop"}],"meta":{}}
					""".formatted(prodId, sellerId));
		});

		HttpServer orderMock = startServer(exchange -> {
			String path = exchange.getRequestURI().getPath();
			String auth = exchange.getRequestHeaders().getFirst("Authorization");
			if ("Bearer cust-jwt".equals(auth) && path.startsWith("/api/v1/orders/seller/")) {
				sellerEndpointHitsByCustomer.incrementAndGet();
			}
			if ("Bearer seller-jwt".equals(auth) && (path.startsWith("/api/v1/orders/me") || path.startsWith("/api/v1/orders/checkout-sessions"))) {
				customerEndpointHitsBySeller.incrementAndGet();
			}
			if (path.equals("/api/v1/orders/me")) {
				return new HttpReply(200, """
						{"data":[
						  {"orderId":"%s","status":"CONFIRMED","totalAmountVnd":500000,"paidAt":"2026-12-10T03:00:00Z"},
						  {"orderId":"%s","status":"PAID","totalAmountVnd":250000,"paidAt":"2026-12-12T04:00:00Z"},
						  {"orderId":"%s","status":"CANCELLED","totalAmountVnd":999000,"createdAt":"2026-12-11T04:00:00Z"},
						  {"orderId":"%s","status":"CONFIRMED","totalAmountVnd":1000000,"paidAt":"2026-10-01T04:00:00Z"}
						],"meta":{"page":1,"size":50,"totalItems":4,"totalPages":1}}
						""".formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
			}
			if (path.equals("/api/v1/orders/checkout-sessions/current")) {
				return new HttpReply(200, """
						{"data":{"checkoutSessionId":"%s","source":"CART","status":"AWAITING_PAYMENT","paymentStatus":"PENDING",
						"paymentUrl":"https://secret-pay.local/checkout","totalAmountVnd":320000,"shippingFeeVnd":0,
						"expiresAt":"2027-01-01T00:00:00Z","isSimulated":true,
						"shippingAddress":{"recipientName":"Hidden Name","recipientPhone":"0901234567","addressDetail":"Secret St"},
						"orders":[{"orderId":"%s","seller":{"sellerId":"%s","sellerName":"Shop A"},"status":"AWAITING_PAYMENT","totalAmountVnd":320000,"itemCount":1,"firstItem":{"productName":"Áo thun"}}]}}
						""".formatted(checkoutId, orderId, sellerId));
			}
			if (path.equals("/api/v1/orders/seller/inventory")) {
				return new HttpReply(200, """
						{"data":[
						  {"productId":"%s","productName":"SP Sắp hết","onHandQuantity":3,"reservedQuantity":1,"availableQuantity":2,"updatedAt":"2026-12-15T00:00:00Z"},
						  {"productId":"%s","productName":"SP Hết hàng","onHandQuantity":0,"reservedQuantity":0,"availableQuantity":0,"updatedAt":"2026-12-15T00:00:00Z"},
						  {"productId":"%s","productName":"SP Còn nhiều","onHandQuantity":50,"reservedQuantity":2,"availableQuantity":48,"updatedAt":"2026-12-15T00:00:00Z"}
						]}
						""".formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
			}
			if (path.equals("/api/v1/orders/seller/orders/" + orderId)) {
				return new HttpReply(200, """
						{"data":{"orderId":"%s","status":"PAID","totalAmountVnd":1000000,"commissionBps":500,"commissionAmountVnd":50000,"sellerAmountVnd":950000,
						"sellerActionDueAt":"2026-12-20T00:00:00Z","allowedActions":["START_PACKING","REJECT"],"isSimulated":true,
						"shippingAddress":{"recipientName":"Buyer PII","recipientPhone":"0988777666","addressDetail":"123 Secret Road"},
						"items":[{"productId":"%s","productName":"Bàn phím cơ","unitPriceVnd":1000000,"quantity":1,"lineTotalVnd":1000000}]}}
						""".formatted(orderId, prodId));
			}
			return new HttpReply(404, "{}");
		});

		HttpServer financeMock = startServer(exchange -> {
			if ("Bearer cust-jwt".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
				sellerEndpointHitsByCustomer.incrementAndGet();
			}
			return new HttpReply(200, """
					{"data":[],"meta":{"page":1,"size":10,"totalItems":7,"totalPages":1},
					"summary":{"settledCommissionVnd":100000,"settledSellerAmountVnd":1900000,"pendingSellerAmountVnd":475000,"refundedGrossVnd":200000}}
					""");
		});

		HttpServer notifMock = startServer(exchange -> {
			if (exchange.getRequestURI().getPath().endsWith("/unread-count")) {
				return new HttpReply(200, "{\"data\":{\"unreadCount\":3}}");
			}
			return new HttpReply(200, """
					{"data":[{"notificationId":"%s","type":"ORDER_DELIVERED","title":"Đơn hàng đã giao","content":"Vui lòng xác nhận nhận hàng","isRead":false,"createdAt":"2026-12-15T01:00:00Z"}],
					"meta":{"page":1,"size":5,"totalItems":3,"totalPages":1}}
					""".formatted(UUID.randomUUID()));
		});

		try {
			// 1. CUSTOMER calls spending, pending checkout, product reviews, notifications, AND tries cross-role seller tools
			AtomicInteger custRound = new AtomicInteger(0);
			AtomicReference<String> custRound2 = new AtomicReference<>();
			geminiServer = startServer(exchange -> {
				String body = readBody(exchange);
				if (custRound.incrementAndGet() == 1) {
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"c1","name":"get_my_spending_summary","args":{"from":"2026-12-01","to":"2026-12-31"}}},
							  {"functionCall":{"id":"c2","name":"get_my_pending_checkout","args":{}}},
							  {"functionCall":{"id":"c3","name":"get_product_reviews","args":{"productId":"%s","limit":5}}},
							  {"functionCall":{"id":"c4","name":"get_my_notifications","args":{"unreadOnly":true,"limit":5}}},
							  {"functionCall":{"id":"x1","name":"get_seller_revenue_summary","args":{}}},
							  {"functionCall":{"id":"x2","name":"get_seller_inventory_alerts","args":{}}},
							  {"functionCall":{"id":"x3","name":"get_seller_order_detail","args":{"orderId":"%s"}}}
							]}}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":40}}
							""".formatted(prodId, orderId));
				}
				custRound2.set(body);
				return new HttpReply(200, """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"a1","name":"answer","args":{"text":"Tháng 12 bạn đã chi tiêu 750.000đ và có 3 thông báo chưa đọc.","productIds":[],"policyIds":[]}}}
						]}}],"usageMetadata":{"promptTokenCount":180,"candidatesTokenCount":25}}
						""");
			});

			AssistantProperties props = new AssistantProperties(
					new AssistantProperties.Clients(
							"",
							"http://127.0.0.1:" + productMock.getAddress().getPort(),
							"",
							"http://127.0.0.1:" + orderMock.getAddress().getPort(),
							"",
							"http://127.0.0.1:" + financeMock.getAddress().getPort(),
							"http://127.0.0.1:" + notifMock.getAddress().getPort(),
							1000, 1500, 2000, 1500),
					new AssistantProperties.Internal("service-token-0123456789abcdef012345"),
					new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
							"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
					new AssistantProperties.Limits(500, 6, 1000, 10, 10, 30, Duration.ZERO, Duration.ofSeconds(5), 50, 200),
					new AssistantProperties.Knowledge(""));
			KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
			PolicyBm25Index bm25 = new PolicyBm25Index(loader);
			ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
			OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

			try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
				GeminiAssistantClient custClient = new GeminiAssistantClient(
						RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);
				AssistantPrincipal customer = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "cust-jwt");
				ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
				LlmResult custRes = custClient.generateAnswer(new LlmRequest(
						customer, "req-new-cust", "tôi đã tiêu bao nhiêu tháng 12?", List.of(), null, List.of(), List.of(),
						hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(custRes.success()).isTrue();
				assertThat(custRes.ownDataToolCalled()).isTrue();
				assertThat(sellerEndpointHitsByCustomer.get()).isZero();
				// Exact math: 500k CONFIRMED + 250k PAID = 750k (Oct 1M excluded by date filter, 999k CANCELLED excluded)
				assertThat(custRound2.get())
						.contains("\"totalSpentVnd\":750000")
						.contains("\"confirmedSpentVnd\":500000")
						.contains("\"inProgressSpentVnd\":250000")
						.contains("\"hasPendingCheckout\":true")
						.contains("Pin rất trâu")
						.contains("\"unreadCount\":3")
						.contains("forbidden_role")
						.doesNotContain("Hidden Name")
						.doesNotContain("0901234567")
						.doesNotContain("secret-pay.local");

				// 2. SELLER calls revenue, catalog (bestseller + hidden), inventory alerts, order detail, AND tries cross-role customer tools
				geminiServer.stop(0);
				AtomicInteger sellerRound = new AtomicInteger(0);
				AtomicReference<String> sellerRound2 = new AtomicReference<>();
				geminiServer = startServer(exchange -> {
					String body = readBody(exchange);
					if (sellerRound.incrementAndGet() == 1) {
						return new HttpReply(200, """
								{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
								  {"functionCall":{"id":"s1","name":"get_seller_revenue_summary","args":{"from":"2026-12-01","to":"2026-12-31"}}},
								  {"functionCall":{"id":"s2","name":"get_seller_catalog","args":{"sort":"soldCount,desc","limit":5}}},
								  {"functionCall":{"id":"s3","name":"get_seller_catalog","args":{"status":"HIDDEN","limit":5}}},
								  {"functionCall":{"id":"s4","name":"get_seller_inventory_alerts","args":{"lowStockOnly":true,"limit":5}}},
								  {"functionCall":{"id":"s5","name":"get_seller_order_detail","args":{"orderId":"%s"}}},
								  {"functionCall":{"id":"x4","name":"get_my_spending_summary","args":{}}},
								  {"functionCall":{"id":"x5","name":"get_my_pending_checkout","args":{}}}
								]}}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":45}}
								""".formatted(orderId));
					}
					sellerRound2.set(body);
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"a2","name":"answer","args":{"text":"Doanh thu gộp đã quyết toán là 2.000.000đ, thực nhận 1.900.000đ (mô phỏng).","productIds":["%s"],"policyIds":[]}}}
							]}}],"usageMetadata":{"promptTokenCount":200,"candidatesTokenCount":30}}
							""".formatted(prodId));
				});

				AssistantProperties sellerProps = new AssistantProperties(
						props.clients(), props.internal(),
						new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
								"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
						props.limits(), props.knowledge());
				GeminiAssistantClient sellerClient = new GeminiAssistantClient(
						RestClient.builder(), sellerProps, catalog, ownData, bm25, executor, JSON);
				AssistantPrincipal seller = new AssistantPrincipal(sellerId, "SELLER", "ACTIVE", "seller-jwt");
				LlmResult sellerRes = sellerClient.generateAnswer(new LlmRequest(
						seller, "req-new-seller", "doanh thu shop tôi và hàng sắp hết?", List.of(), null, List.of(), List.of(),
						hints, List.of(), List.of(), Set.of("PUBLIC", "SELLER"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(sellerRes.success()).isTrue();
				assertThat(sellerRes.ownDataToolCalled()).isTrue();
				assertThat(customerEndpointHitsBySeller.get()).isZero();
				assertThat(observedCatalogQuery.get()).contains("sellerId=" + sellerId).contains("sort=soldCount,desc");
				assertThat(sellerRound2.get())
						.contains("\"settledGrossRevenueVnd\":2000000")
						.contains("\"settledNetRevenueVnd\":1900000")
						.contains("\"settledCommissionVnd\":100000")
						.contains("Top Shop Product")
						.contains("Sản phẩm ẩn 1")
						.contains("\"outOfStockCount\":1")
						.contains("\"lowStockCount\":1")
						.contains("Bàn phím cơ")
						.contains("forbidden_role")
						.doesNotContain("SP Còn nhiều")
						.doesNotContain("Buyer PII")
						.doesNotContain("0988777666")
						.doesNotContain("123 Secret Road");
			}
		}
		finally {
			productMock.stop(0);
			orderMock.stop(0);
			financeMock.stop(0);
			notifMock.stop(0);
		}
	}

	@Test
	void executesAccountAddressRefundShopCategorySettlementAndMovementToolsWithStrictPiiStripAndRoleIsolation() throws Exception {
		UUID prodId = UUID.randomUUID();
		UUID orderId = UUID.randomUUID();
		UUID checkoutId = UUID.randomUUID();
		AtomicInteger sellerToolHitsByCustomer = new AtomicInteger(0);
		AtomicInteger customerToolHitsBySeller = new AtomicInteger(0);

		HttpServer identityMock = startServer(exchange -> {
			String path = exchange.getRequestURI().getPath();
			String auth = exchange.getRequestHeaders().getFirst("Authorization");
			if ("Bearer seller-jwt".equals(auth) && path.startsWith("/api/v1/identity/customers/")) {
				customerToolHitsBySeller.incrementAndGet();
			}
			if (path.equals("/api/v1/identity/sellers")) {
				return new HttpReply(200, """
						{"data":[{"sellerId":"%s","sellerName":"Tech Store VN","description":"Chuyên phụ kiện chính hãng"}],"meta":{"totalItems":1}}
						""".formatted(UUID.randomUUID()));
			}
			if (path.equals("/api/v1/identity/users/me")) {
				if ("Bearer seller-jwt".equals(auth)) {
					return new HttpReply(200, """
							{"data":{"userId":"%s","accountType":"SELLER","email":"seller-secret@mail.vn","authMethod":"EMAIL",
							"fullName":"Tech Store VN","phoneNumber":"0911222333","accountStatus":"ACTIVE","userStatus":"ACTIVE",
							"accessMode":"FULL","sellerProfile":{"approvalStatus":"APPROVED","sellerStatus":"ACTIVE","description":"Uy tín"}}}
							""".formatted(UUID.randomUUID()));
				}
				return new HttpReply(200, """
						{"data":{"userId":"%s","accountType":"CUSTOMER","email":"cust-secret@mail.vn","authMethod":"EMAIL",
						"fullName":"Nguyen Secret Name","phoneNumber":"0988111222","accountStatus":"ACTIVE","userStatus":"ACTIVE",
						"accessMode":"FULL","customerProfile":{"status":"ACTIVE","paymentBlocked":false}}}
						""".formatted(UUID.randomUUID()));
			}
			if (path.equals("/api/v1/identity/customers/me/addresses")) {
				return new HttpReply(200, """
						{"data":[{"addressId":"%s","recipientName":"Private Recipient","recipientPhone":"0977666555",
						"provinceName":"Hà Nội","wardName":"Phường Dịch Vọng","addressDetail":"Số 88 Ngõ Bí Mật"}],
						"meta":{"maxAddresses":3}}
						""".formatted(UUID.randomUUID()));
			}
			return new HttpReply(404, "{}");
		});

		HttpServer paymentMock = startServer(exchange -> {
			if ("Bearer seller-jwt".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
				customerToolHitsBySeller.incrementAndGet();
			}
			return new HttpReply(200, """
					{"data":[{"refundId":"%s","orderId":"%s","amountVnd":250000,"status":"SUCCESS","retryCycle":0,"canRetry":false,"isSimulated":true}],
					"meta":{"page":1,"size":1,"totalItems":1,"totalPages":1}}
					""".formatted(UUID.randomUUID(), orderId));
		});

		HttpServer orderMock = startServer(exchange -> {
			String path = exchange.getRequestURI().getPath();
			if ("Bearer cust-jwt".equals(exchange.getRequestHeaders().getFirst("Authorization"))
					&& path.startsWith("/api/v1/orders/seller/")) {
				sellerToolHitsByCustomer.incrementAndGet();
			}
			if (path.startsWith("/api/v1/orders/checkout-sessions/")) {
				return new HttpReply(200, """
						{"data":{"checkoutSessionId":"%s","source":"CART","status":"CLOSED","closeReason":"EXPIRED",
						"paymentStatus":"EXPIRED","totalAmountVnd":250000,"shippingFeeVnd":0,"isSimulated":true,"orders":[]}}
						""".formatted(checkoutId));
			}
			return new HttpReply(200, """
					{"data":[{"movementId":"%s","movementType":"SALE","quantityDelta":-2,"actorType":"SYSTEM","note":"Checkout paid","createdAt":"2026-12-20T05:00:00Z"}],
					"meta":{"page":1,"size":5,"totalItems":1,"totalPages":1}}
					""".formatted(UUID.randomUUID()));
		});

		HttpServer financeMock = startServer(exchange -> {
			if ("Bearer cust-jwt".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
				sellerToolHitsByCustomer.incrementAndGet();
			}
			return new HttpReply(200, """
					{"data":[{"settlementId":"%s","orderId":"%s","grossAmountVnd":1000000,"commissionBpsSnapshot":500,"commissionAmountVnd":50000,"sellerAmountVnd":950000,"status":"SETTLED","isSimulated":true}],
					"meta":{"page":1,"size":5,"totalItems":1,"totalPages":1}}
					""".formatted(UUID.randomUUID(), orderId));
		});

		try {
			// 1. CUSTOMER: list_categories, search_shops, get_shop_detail, get_my_account_status, get_my_address_summary, get_my_refunds, get_my_checkout_detail + blocks seller tools
			AtomicInteger custRound = new AtomicInteger(0);
			AtomicReference<String> custRound2 = new AtomicReference<>();
			geminiServer = startServer(exchange -> {
				String body = readBody(exchange);
				if (custRound.incrementAndGet() == 1) {
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"c1","name":"list_categories","args":{}}},
							  {"functionCall":{"id":"c2","name":"search_shops","args":{"query":"Tech","limit":5}}},
							  {"functionCall":{"id":"c2b","name":"get_shop_detail","args":{"sellerId":"%s"}}},
							  {"functionCall":{"id":"c3","name":"get_my_account_status","args":{}}},
							  {"functionCall":{"id":"c4","name":"get_my_address_summary","args":{}}},
							  {"functionCall":{"id":"c5","name":"get_my_refunds","args":{"checkoutSessionId":"%s"}}},
							  {"functionCall":{"id":"c6","name":"get_my_checkout_detail","args":{"checkoutSessionId":"%s"}}},
							  {"functionCall":{"id":"x1","name":"get_seller_settlements","args":{}}},
							  {"functionCall":{"id":"x2","name":"get_seller_inventory_movements","args":{"productId":"%s"}}},
							  {"functionCall":{"id":"x3","name":"get_seller_product_detail","args":{"productId":"%s"}}},
							  {"functionCall":{"id":"x4","name":"get_seller_withdrawal_detail","args":{"withdrawalId":"%s"}}}
							]}}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":40}}
							""".formatted(UUID.randomUUID(), checkoutId, checkoutId, prodId, prodId, UUID.randomUUID()));
				}
				custRound2.set(body);
				return new HttpReply(200, """
						{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
						  {"functionCall":{"id":"a1","name":"answer","args":{"text":"Tài khoản của bạn đang ACTIVE, đã lưu 1/3 địa chỉ tại Hà Nội và có 1 khoản hoàn tiền 250.000đ thành công (mô phỏng).","productIds":[],"policyIds":[]}}}
						]}}],"usageMetadata":{"promptTokenCount":190,"candidatesTokenCount":30}}
						""");
			});

			AssistantProperties props = new AssistantProperties(
					new AssistantProperties.Clients(
							"http://127.0.0.1:" + identityMock.getAddress().getPort(),
							"",
							"",
							"http://127.0.0.1:" + orderMock.getAddress().getPort(),
							"http://127.0.0.1:" + paymentMock.getAddress().getPort(),
							"http://127.0.0.1:" + financeMock.getAddress().getPort(),
							"",
							1000, 1500, 2000, 1500),
					new AssistantProperties.Internal("service-token-0123456789abcdef012345"),
					new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
							"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
					new AssistantProperties.Limits(500, 6, 1000, 10, 10, 30, Duration.ZERO, Duration.ofSeconds(5), 50, 200),
					new AssistantProperties.Knowledge(""));
			KnowledgeLoader loader = new KnowledgeLoader(props, JSON);
			PolicyBm25Index bm25 = new PolicyBm25Index(loader);
			ProductCatalogClient catalog = new ProductCatalogClient(RestClient.builder(), RestClient.builder(), props, Clock.systemUTC());
			OwnAccountDataClient ownData = new OwnAccountDataClient(RestClient.builder(), RestClient.builder(), props, JSON);

			try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
				GeminiAssistantClient custClient = new GeminiAssistantClient(
						RestClient.builder(), props, catalog, ownData, bm25, executor, JSON);
				AssistantPrincipal customer = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "cust-jwt");
				ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
				List<ProductCatalogClient.CategorySummary> cats = List.of(
						new ProductCatalogClient.CategorySummary(UUID.randomUUID(), "Thời trang", "VISIBLE"),
						new ProductCatalogClient.CategorySummary(UUID.randomUUID(), "Sức khỏe", "VISIBLE"));
				LlmResult custRes = custClient.generateAnswer(new LlmRequest(
						customer, "req-full-cust", "kiểm tra tài khoản, địa chỉ và hoàn tiền của tôi", List.of(), null,
						List.of(), cats, hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(custRes.success()).isTrue();
				assertThat(custRes.ownDataToolCalled()).isTrue();
				assertThat(sellerToolHitsByCustomer.get()).isZero();
				assertThat(custRound2.get())
						.contains("Thời trang", "Sức khỏe")
						.contains("Tech Store VN")
						.contains("\"hasPhoneNumber\":true")
						.contains("\"savedCount\":1", "\"maxAddresses\":3", "Hà Nội")
						.contains("\"totalSucceededRefundVnd\":250000")
						.contains("forbidden_role")
						// Strict PII stripping assertions:
						.doesNotContain("cust-secret@mail.vn")
						.doesNotContain("Nguyen Secret Name")
						.doesNotContain("0988111222")
						.doesNotContain("Private Recipient")
						.doesNotContain("0977666555")
						.doesNotContain("Số 88 Ngõ Bí Mật");

				// 2. SELLER: get_my_account_status, get_seller_settlements, get_seller_inventory_movements + blocks customer tools
				geminiServer.stop(0);
				AtomicInteger sellerRound = new AtomicInteger(0);
				AtomicReference<String> sellerRound2 = new AtomicReference<>();
				geminiServer = startServer(exchange -> {
					String body = readBody(exchange);
					if (sellerRound.incrementAndGet() == 1) {
						return new HttpReply(200, """
								{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
								  {"functionCall":{"id":"s1","name":"get_my_account_status","args":{}}},
								  {"functionCall":{"id":"s2","name":"get_seller_settlements","args":{"orderId":"%s","status":"SETTLED"}}},
								  {"functionCall":{"id":"s3","name":"get_seller_inventory_movements","args":{"productId":"%s","limit":5}}},
								  {"functionCall":{"id":"x3","name":"get_my_address_summary","args":{}}},
								  {"functionCall":{"id":"x4","name":"get_my_refunds","args":{"checkoutSessionId":"%s"}}}
								]}}],"usageMetadata":{"promptTokenCount":110,"candidatesTokenCount":40}}
								""".formatted(orderId, prodId, checkoutId));
					}
					sellerRound2.set(body);
					return new HttpReply(200, """
							{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
							  {"functionCall":{"id":"a2","name":"answer","args":{"text":"Shop Tech Store VN đang APPROVED/ACTIVE, đơn đã quyết toán thực nhận 950.000đ (mô phỏng).","productIds":[],"policyIds":[]}}}
							]}}],"usageMetadata":{"promptTokenCount":190,"candidatesTokenCount":30}}
							""");
				});

				AssistantProperties sellerProps = new AssistantProperties(
						props.clients(), props.internal(),
						new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
								"http://127.0.0.1:" + geminiServer.getAddress().getPort(), "minimal", -1, 700, 8000, 2, 16),
						props.limits(), props.knowledge());
				GeminiAssistantClient sellerClient = new GeminiAssistantClient(
						RestClient.builder(), sellerProps, catalog, ownData, bm25, executor, JSON);
				AssistantPrincipal seller = new AssistantPrincipal(UUID.randomUUID(), "SELLER", "ACTIVE", "seller-jwt");
				LlmResult sellerRes = sellerClient.generateAnswer(new LlmRequest(
						seller, "req-full-seller", "shop tôi được duyệt chưa và đơn đã quyết toán chưa?", List.of(), null,
						List.of(), cats, hints, List.of(), List.of(), Set.of("PUBLIC", "SELLER"), System.nanoTime() + 8_000_000_000L, null));

				assertThat(sellerRes.success()).isTrue();
				assertThat(sellerRes.ownDataToolCalled()).isTrue();
				assertThat(customerToolHitsBySeller.get()).isZero();
				assertThat(sellerRound2.get())
						.contains("\"approvalStatus\":\"APPROVED\"")
						.contains("\"sellerAmountVnd\":950000")
						.contains("\"movementType\":\"SALE\"")
						.contains("forbidden_role")
						.doesNotContain("seller-secret@mail.vn")
						.doesNotContain("0911222333");
			}
		}
		finally {
			identityMock.stop(0);
			paymentMock.stop(0);
			orderMock.stop(0);
			financeMock.stop(0);
		}
	}

	private static AssistantProperties defaultProps(String productUrl, String geminiUrl) {
		return new AssistantProperties(
				new AssistantProperties.Clients("", productUrl, "", "", "", "", "", 1000, 1500, 2000, 1500),
				new AssistantProperties.Internal("service-token-0123456789abcdef012345"),
				new AssistantProperties.Llm("gemini", true, "gemini-3.5-flash-lite", "test-gemini-key",
						geminiUrl, "minimal", -1, 700, 8000, 2, 16),
				new AssistantProperties.Limits(500, 6, 1000, 10, 10, 30, Duration.ZERO, Duration.ofSeconds(5), 50, 200),
				new AssistantProperties.Knowledge(""));
	}

	private static HttpServer startServer(java.util.function.Function<com.sun.net.httpserver.HttpExchange, HttpReply> handler)
			throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			HttpReply reply = handler.apply(exchange);
			byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(reply.status(), bytes.length);
			try (var out = exchange.getResponseBody()) {
				out.write(bytes);
			}
			exchange.close();
		});
		server.start();
		return server;
	}

	private static String readBody(com.sun.net.httpserver.HttpExchange exchange) {
		try {
			return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException ex) {
			throw new java.io.UncheckedIOException(ex);
		}
	}

	private record HttpReply(int status, String body) {}
}
