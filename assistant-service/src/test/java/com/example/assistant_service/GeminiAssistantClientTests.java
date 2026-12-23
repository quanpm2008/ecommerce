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

	private static AssistantProperties defaultProps(String productUrl, String geminiUrl) {
		return new AssistantProperties(
				new AssistantProperties.Clients("", productUrl, "", "", "", "", 1000, 1500, 2000, 1500),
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
