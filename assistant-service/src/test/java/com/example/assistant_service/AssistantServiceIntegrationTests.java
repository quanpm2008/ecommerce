package com.example.assistant_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.assistant_service.client.ProductCatalogClient;
import com.example.assistant_service.repository.AssistantStore;
import com.example.assistant_service.repository.AssistantStore.CleanupStats;
import com.example.assistant_service.service.AssistantStateCleanupJob;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {
				"eureka.client.enabled=false",
				"spring.cloud.discovery.enabled=false",
				"assistant.internal.service-token=assistant-service-test-token-0123456789abcd",
				"assistant.llm.api-key=test-gemini-key",
				"assistant.llm.model=gemini-3.5-flash-lite",
				"assistant.limits.rate-per-minute=25",
				"assistant.limits.daily-llm-quota=5",
				"assistant.limits.config-cache-ttl=PT0S"
		})
@Import(AssistantServiceIntegrationTests.DatabaseInfra.class)
class AssistantServiceIntegrationTests {

	private static final UUID CUSTOMER_A = UUID.fromString("11000000-0000-4000-8000-000000000001");
	private static final UUID CUSTOMER_B = UUID.fromString("11000000-0000-4000-8000-000000000002");
	private static final UUID SELLER_1 = UUID.fromString("22000000-0000-4000-8000-000000000001");
	private static final UUID ADMIN_1 = UUID.fromString("33000000-0000-4000-8000-000000000001");
	private static final UUID PROD_IN_STOCK = UUID.fromString("44000000-0000-4000-8000-000000000001");
	private static final UUID PROD_OUT_OF_STOCK = UUID.fromString("44000000-0000-4000-8000-000000000002");
	private static final UUID PROD_OVER_BUDGET = UUID.fromString("44000000-0000-4000-8000-000000000003");
	private static final UUID PROD_4 = UUID.fromString("44000000-0000-4000-8000-000000000004");
	private static final UUID PROD_5 = UUID.fromString("44000000-0000-4000-8000-000000000005");
	private static final UUID PROD_6 = UUID.fromString("44000000-0000-4000-8000-000000000006");
	private static final UUID CAT_ELECTRONICS = UUID.fromString("55000000-0000-4000-8000-000000000003");
	private static final UUID CAT_PHONE = UUID.fromString("55000000-0000-4000-8000-000000000002");

	private static final Map<String, String> SESSIONS = new ConcurrentHashMap<>();
	private static final AtomicReference<String> LAST_PRODUCT_AUTH = new AtomicReference<>();
	private static final AtomicReference<String> LAST_PRODUCT_QUERY = new AtomicReference<>();
	private static final AtomicReference<String> LAST_CART_AUTH = new AtomicReference<>();
	private static final AtomicReference<String> LAST_ORDER_AUTH = new AtomicReference<>();
	private static final AtomicReference<String> LAST_PAYMENT_AUTH = new AtomicReference<>();
	private static final AtomicReference<String> LAST_FINANCE_AUTH = new AtomicReference<>();
	private static final AtomicReference<String> CART_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> ORDER_LIST_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> ORDER_DETAIL_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> SELLER_ORDER_LIST_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> PAYMENT_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> FINANCE_WALLET_STUB_BODY = new AtomicReference<>();
	private static final AtomicReference<String> LAST_GEMINI_PAYLOAD = new AtomicReference<>();
	private static final AtomicReference<String> GEMINI_OVERRIDE_REPLY = new AtomicReference<>();
	private static final java.util.Queue<String> GEMINI_REPLY_QUEUE = new java.util.concurrent.ConcurrentLinkedQueue<>();
	private static final java.util.concurrent.atomic.AtomicLong DETAIL_DELAY_MS = new java.util.concurrent.atomic.AtomicLong(0L);
	private static final java.util.concurrent.atomic.AtomicInteger DETAIL_IN_FLIGHT = new java.util.concurrent.atomic.AtomicInteger(0);
	private static final java.util.concurrent.atomic.AtomicInteger DETAIL_MAX_CONCURRENT = new java.util.concurrent.atomic.AtomicInteger(0);

	private static final HttpServer IDENTITY_STUB = startIdentityStub();
	private static final HttpServer PRODUCT_STUB = startProductStub();
	private static final HttpServer CART_STUB = startCartStub();
	private static final HttpServer ORDER_STUB = startOrderStub();
	private static final HttpServer PAYMENT_STUB = startPaymentStub();
	private static final HttpServer FINANCE_STUB = startFinanceStub();
	private static final HttpServer GEMINI_STUB = startGeminiStub();
	private static final HttpClient HTTP = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	AssistantStore store;

	@Autowired
	MeterRegistry meterRegistry;

	@Autowired
	JsonMapper json;

	@Autowired
	ProductCatalogClient productCatalogClient;

	@Autowired
	AssistantStateCleanupJob cleanupJob;

	@DynamicPropertySource
	static void registerProperties(DynamicPropertyRegistry registry) {
		registry.add("assistant.clients.identity-url", () -> "http://127.0.0.1:" + IDENTITY_STUB.getAddress().getPort());
		registry.add("assistant.clients.product-url", () -> "http://127.0.0.1:" + PRODUCT_STUB.getAddress().getPort());
		registry.add("assistant.clients.cart-url", () -> "http://127.0.0.1:" + CART_STUB.getAddress().getPort());
		registry.add("assistant.clients.order-url", () -> "http://127.0.0.1:" + ORDER_STUB.getAddress().getPort());
		registry.add("assistant.clients.payment-url", () -> "http://127.0.0.1:" + PAYMENT_STUB.getAddress().getPort());
		registry.add("assistant.clients.finance-url", () -> "http://127.0.0.1:" + FINANCE_STUB.getAddress().getPort());
		registry.add("assistant.llm.base-url", () -> "http://127.0.0.1:" + GEMINI_STUB.getAddress().getPort());
	}

	@BeforeEach
	void reset() {
		jdbc.update("DELETE FROM chat_turns");
		jdbc.update("DELETE FROM chat_sessions");
		jdbc.update("DELETE FROM user_rate_limit_buckets");
		jdbc.update("DELETE FROM assistant_daily_quota");
		store.setLlmEnabled(true);
		SESSIONS.clear();
		LAST_PRODUCT_AUTH.set(null);
		LAST_PRODUCT_QUERY.set(null);
		LAST_CART_AUTH.set(null);
		LAST_ORDER_AUTH.set(null);
		LAST_PAYMENT_AUTH.set(null);
		LAST_FINANCE_AUTH.set(null);
		CART_STUB_BODY.set("{\"data\":{\"cartId\":null,\"groups\":[]}}");
		ORDER_LIST_STUB_BODY.set("{\"data\":[],\"meta\":{}}");
		ORDER_DETAIL_STUB_BODY.set("{\"data\":{\"items\":[]}}");
		SELLER_ORDER_LIST_STUB_BODY.set("{\"data\":[],\"meta\":{}}");
		PAYMENT_STUB_BODY.set("{\"data\":null}");
		FINANCE_WALLET_STUB_BODY.set("{\"data\":{\"pendingBalanceVnd\":0,\"availableBalanceVnd\":0,\"totalWithdrawnVnd\":0,\"minWithdrawalVnd\":10000,\"canWithdraw\":false,\"isFrozen\":false,\"isSimulated\":true}}");
		LAST_GEMINI_PAYLOAD.set(null);
		GEMINI_OVERRIDE_REPLY.set(null);
		GEMINI_REPLY_QUEUE.clear();
		DETAIL_DELAY_MS.set(0L);
		DETAIL_IN_FLIGHT.set(0);
		DETAIL_MAX_CONCURRENT.set(0);

		registerSession("cust-a", CUSTOMER_A, "CUSTOMER", "ACTIVE", "ACTIVE", true);
		registerSession("cust-hist", UUID.randomUUID(), "CUSTOMER", "ACTIVE", "ACTIVE", true);
		registerSession("cust-b", CUSTOMER_B, "CUSTOMER", "ACTIVE", "ACTIVE", true);
		registerSession("seller-1", SELLER_1, "SELLER", "ACTIVE", "ACTIVE", true);
		registerSession("admin-1", ADMIN_1, "ADMIN", "ACTIVE", "ACTIVE", true);
		registerSession("disabled-u", UUID.randomUUID(), "CUSTOMER", "DISABLED", "DISABLED", false);
		registerSession("revoked-u", UUID.randomUUID(), "CUSTOMER", "ACTIVE", "ACTIVE", false);
	}

	@Test
	void enforcesAuthRolesAndSessionOwnershipBoundaries() throws Exception {
		// 1. Missing bearer token -> 401 UNAUTHENTICATED
		var unauth = postChat(null, "{\"message\":\"laptop dưới 20 triệu\"}");
		assertThat(unauth.statusCode()).isEqualTo(401);
		assertThat(json.readTree(unauth.body()).at("/error/code").asString()).isEqualTo("UNAUTHENTICATED");

		// 2. Revoked session -> 401; Disabled user -> 403 ACCOUNT_DISABLED; Admin -> 403 FORBIDDEN
		assertThat(postChat("revoked-u", "{\"message\":\"laptop\"}").statusCode()).isEqualTo(401);
		var disabled = postChat("disabled-u", "{\"message\":\"laptop\"}");
		assertThat(disabled.statusCode()).isEqualTo(403);
		assertThat(json.readTree(disabled.body()).at("/error/code").asString()).isEqualTo("ACCOUNT_DISABLED");

		var adminResp = postChat("admin-1", "{\"message\":\"laptop dưới 20 triệu\"}");
		assertThat(adminResp.statusCode()).isEqualTo(403);
		assertThat(json.readTree(adminResp.body()).at("/error/code").asString()).isEqualTo("FORBIDDEN");

		// 3. Cross-session IDOR: Customer B cannot access or continue Customer A's session
		var createdA = postChat("cust-a", "{\"message\":\"chờ thanh toán bao lâu?\"}");
		assertThat(createdA.statusCode()).isEqualTo(200);
		String sessionA = json.readTree(createdA.body()).at("/data/sessionId").asString();

		var crossRead = send("GET", "/api/v1/assistant/sessions/" + sessionA, "cust-b", null);
		assertThat(crossRead.statusCode()).isEqualTo(404);

		var crossPost = postChat("cust-b", "{\"sessionId\":\"" + sessionA + "\",\"message\":\"tiếp tục\"}");
		assertThat(crossPost.statusCode()).isEqualTo(404);

		var ownRead = send("GET", "/api/v1/assistant/sessions/" + sessionA, "cust-a", null);
		assertThat(ownRead.statusCode()).isEqualTo(200);
		assertThat(json.readTree(ownRead.body()).at("/data/turns").size()).isEqualTo(2);
	}

	@Test
	void customerCannotAccessSellerPolicyWhileSellerGetsCommissionPolicy() throws Exception {
		// Customer asking about seller commission must NOT hit Tier 1 SELLER FAQ or leak SELLER policy chunk
		var custResp = postChat("cust-a", "{\"message\":\"sàn thu hoa hồng bao nhiêu phần trăm?\"}");
		assertThat(custResp.statusCode()).isEqualTo(200);
		JsonNode custData = json.readTree(custResp.body()).path("data");
		assertThat(custData.path("tier").asString()).isEqualTo("TIER_3_LLM");
		for (JsonNode cite : custData.path("citations")) {
			assertThat(cite.path("policyId").asString()).doesNotStartWith("06-quy-dinh-nguoi-ban");
		}
		assertThat(LAST_GEMINI_PAYLOAD.get()).doesNotContain("06-quy-dinh-nguoi-ban");

		// Seller asking same question hits Tier 1 SELLER FAQ immediately
		var sellerResp = postChat("seller-1", "{\"message\":\"sàn thu hoa hồng bao nhiêu phần trăm?\"}");
		assertThat(sellerResp.statusCode()).isEqualTo(200);
		JsonNode sellerData = json.readTree(sellerResp.body()).path("data");
		assertThat(sellerData.path("tier").asString()).isEqualTo("TIER_1_POLICY");
		assertThat(sellerData.at("/citations/0/policyId").asString()).isEqualTo("06-quy-dinh-nguoi-ban#muc-3");
	}

	@Test
	void tier2ForwardsUserTokenAndHandlesEmptyCatalogWithoutLlm() throws Exception {
		var ok = postChat("cust-a", "{\"message\":\"laptop để viết code dưới 20 triệu\"}");
		assertThat(ok.statusCode()).isEqualTo(200);
		JsonNode data = json.readTree(ok.body()).path("data");
		assertThat(data.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(data.path("fallback").asBoolean()).isFalse();
		assertThat(data.path("products").size()).isEqualTo(1);
		assertThat(data.at("/products/0/productId").asString()).isEqualTo(PROD_IN_STOCK.toString());
		assertThat(LAST_PRODUCT_AUTH.get()).isEqualTo("Bearer cust-a");
		assertThat(LAST_PRODUCT_QUERY.get()).contains("maxPriceVnd=20000000");

		// Empty result stays at Tier 2 without hitting Gemini
		var empty = postChat("cust-a", "{\"message\":\"laptop giá dưới 100 nghìn\"}");
		assertThat(empty.statusCode()).isEqualTo(200);
		JsonNode emptyData = json.readTree(empty.body()).path("data");
		assertThat(emptyData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(emptyData.path("products").size()).isZero();
		assertThat(LAST_GEMINI_PAYLOAD.get()).isNull();
	}

	@Test
	void tier3EnforcesGroundingRedactsPiiAndSupportsKillSwitchAndPrometheus() throws Exception {
		// Gemini tries to suggest 1 valid + 1 out-of-stock + 1 over-budget + 1 hallucinated ID
		UUID fakeId = UUID.randomUUID();
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Gợi ý **Laptop Dell 14** phù hợp dưới 15 triệu.",
				    "productIds":["%s","%s","%s","%s"],
				    "policyIds":["fake-policy#muc-1"]}}}
				]}}],"usageMetadata":{"promptTokenCount":150,"candidatesTokenCount":40}}
				""".formatted(PROD_IN_STOCK, PROD_OUT_OF_STOCK, PROD_OVER_BUDGET, fakeId));

		var t3 = postChat("cust-a",
				"{\"message\":\"tư vấn laptop sinh viên IT dưới 15 triệu, số tôi 0912345678 mail a@b.vn\"}");
		assertThat(t3.statusCode()).isEqualTo(200);
		JsonNode data = json.readTree(t3.body()).path("data");
		assertThat(data.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(data.path("fallback").asBoolean()).isFalse();
		assertThat(data.path("products").size()).isEqualTo(1);
		assertThat(data.at("/products/0/productId").asString()).isEqualTo(PROD_IN_STOCK.toString());
		assertThat(data.path("citations").size()).isZero();

		// PII redacted before reaching Gemini
		assertThat(LAST_GEMINI_PAYLOAD.get()).doesNotContain("0912345678").doesNotContain("a@b.vn");
		assertThat(LAST_GEMINI_PAYLOAD.get()).contains("[PHONE_REDACTED]").contains("[EMAIL_REDACTED]");

		// Kill-switch off: Tier 2 still works, Tier 3 returns LLM_DISABLED fallback
		store.setLlmEnabled(false);
		assertThat(json.readTree(postChat("cust-a", "{\"message\":\"laptop dell dưới 20 triệu\"}").body())
				.at("/data/tier").asString()).isEqualTo("TIER_2_RULE");
		JsonNode disabledT3 = json.readTree(postChat("cust-a", "{\"message\":\"so sánh giúp tôi\"}").body()).path("data");
		assertThat(disabledT3.path("fallback").asBoolean()).isTrue();
		assertThat(disabledT3.path("fallbackReason").asString()).isEqualTo("LLM_DISABLED");

		// Micrometer metrics recorded accurately (Prometheus registry exported at runtime)
		assertThat(meterRegistry.find("assistant_requests_total").counters()).isNotEmpty();
		assertThat(meterRegistry.find("assistant_dropped_ids_total").tag("type", "product").counter().count())
				.isGreaterThanOrEqualTo(3.0);
		assertThat(meterRegistry.find("assistant_dropped_ids_total").tag("type", "policy").counter().count())
				.isGreaterThanOrEqualTo(1.0);
		assertThat(meterRegistry.find("assistant_llm_tokens_total").counters()).isNotEmpty();
		assertThat(meterRegistry.find("assistant_fallbacks_total").tag("reason", "LLM_DISABLED").counter().count())
				.isGreaterThanOrEqualTo(1.0);

		var health = HTTP.send(
				HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health")).GET().build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(health.statusCode()).isEqualTo(200);
	}

	@Test
	void enforcesDailyLlmQuotaAndPerUserRateLimit() throws Exception {
		// Daily LLM quota = 5 for cust-b
		for (int i = 0; i < 5; i++) {
			var resp = postChat("cust-b", "{\"message\":\"so sánh giúp tôi lượt " + i + "\"}");
			assertThat(resp.statusCode()).isEqualTo(200);
			assertThat(json.readTree(resp.body()).at("/data/fallback").asBoolean()).isFalse();
		}
		var quotaExceeded = postChat("cust-b", "{\"message\":\"so sánh thêm lần 6\"}");
		assertThat(quotaExceeded.statusCode()).isEqualTo(200);
		assertThat(json.readTree(quotaExceeded.body()).at("/data/fallback").asBoolean()).isTrue();
		assertThat(json.readTree(quotaExceeded.body()).at("/data/fallbackReason").asString())
				.isEqualTo("QUOTA_EXCEEDED");

		// Rate limit per minute = 25 (already sent 6 above, send 19 more -> 25th succeeds, 26th gets 429)
		for (int i = 0; i < 19; i++) {
			assertThat(postChat("cust-b", "{\"message\":\"chờ thanh toán bao lâu?\"}").statusCode()).isEqualTo(200);
		}
		var rateLimited = postChat("cust-b", "{\"message\":\"chờ thanh toán bao lâu?\"}");
		assertThat(rateLimited.statusCode()).isEqualTo(429);
		assertThat(json.readTree(rateLimited.body()).at("/error/code").asString()).isEqualTo("RATE_LIMITED");
	}

	@Test
	void relaxesCategoryMismatchAndResolvesShownProductsInParallel() throws Exception {
		// 1. Category mismatch relaxation at Tier 2: "tai nghe dưới 500k" succeeds when categoryId filter drops
		var earphone = postChat("cust-a", "{\"message\":\"tai nghe dưới 500k\"}");
		assertThat(earphone.statusCode()).isEqualTo(200);
		JsonNode earData = json.readTree(earphone.body()).path("data");
		assertThat(earData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(earData.path("products").size()).isEqualTo(1);
		assertThat(earData.at("/products/0/productId").asString()).isEqualTo(PROD_4.toString());
		assertThat(LAST_PRODUCT_QUERY.get()).contains("q=tai%20nghe").doesNotContain("%2520");

		// 2. Parallel resolveShownProducts: seed 4 shown products and enforce 200ms latency per detail call
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Đã gợi ý 4 mẫu.","productIds":["%s","%s","%s","%s"],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":10}}
				""".formatted(PROD_IN_STOCK, PROD_4, PROD_5, PROD_6));
		var seedFour = postChat("cust-a", "{\"message\":\"gợi ý chuột và bàn phím phù hợp\"}");
		assertThat(seedFour.statusCode()).isEqualTo(200);
		assertThat(json.readTree(seedFour.body()).at("/data/products").size()).isEqualTo(4);
		String sessionId = json.readTree(seedFour.body()).at("/data/sessionId").asString();

		DETAIL_DELAY_MS.set(200L);
		DETAIL_MAX_CONCURRENT.set(0);
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Đã so sánh 4 mẫu.","productIds":["%s","%s"],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":90,"candidatesTokenCount":20}}
				""".formatted(PROD_IN_STOCK, PROD_4));

		var t3Compare = postChat("cust-a", "{\"sessionId\":\"" + sessionId + "\",\"message\":\"so sánh các sản phẩm vừa hiện\"}");
		assertThat(t3Compare.statusCode()).isEqualTo(200);
		assertThat(DETAIL_MAX_CONCURRENT.get()).isGreaterThanOrEqualTo(2);
		assertThat(LAST_GEMINI_PAYLOAD.get()).contains(PROD_IN_STOCK.toString(), PROD_4.toString(), PROD_5.toString(), PROD_6.toString());
	}

	@Test
	void handlesNewestTopRatedAndBestsellerQueriesWithoutNumericNoise() throws Exception {
		var newest = postChat("cust-a", "{\"message\":\"5 sản phẩm mới nhất\"}");
		assertThat(newest.statusCode()).isEqualTo(200);
		assertThat(json.readTree(newest.body()).at("/data/tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(json.readTree(newest.body()).at("/data/products").size()).isGreaterThan(0);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("sort=createdAt,desc").doesNotContain("q=5");

		var topRated = postChat("cust-a", "{\"message\":\"5 sản phẩm có đánh giá cao nhất\"}");
		assertThat(topRated.statusCode()).isEqualTo(200);
		assertThat(json.readTree(topRated.body()).at("/data/tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(json.readTree(topRated.body()).at("/data/products").size()).isGreaterThan(0);
		assertThat(json.readTree(topRated.body()).at("/data/answer").asString()).contains("đánh giá cao nhất");
		assertThat(LAST_PRODUCT_QUERY.get()).contains("sort=ratingAverage,desc").doesNotContain("q=");

		LAST_PRODUCT_QUERY.set(null);
		var bestseller = postChat("cust-a", "{\"message\":\"5 sản phẩm bán chạy nhất\"}");
		assertThat(bestseller.statusCode()).isEqualTo(200);
		JsonNode bestData = json.readTree(bestseller.body()).path("data");
		assertThat(bestData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(bestData.path("answer").asString()).contains("bán chạy nhất");
		assertThat(bestData.path("products").size()).isEqualTo(1);
		assertThat(bestData.at("/products/0/soldCount").asLong()).isEqualTo(6L);
		assertThat(LAST_PRODUCT_QUERY.get())
				.contains("sort=soldCount,desc")
				.contains("minSoldCount=1")
				.doesNotContain("q=");

		var emptyBestseller = postChat("cust-a", "{\"message\":\"5 sản phẩm bán chạy dưới 100 nghìn\"}");
		assertThat(emptyBestseller.statusCode()).isEqualTo(200);
		JsonNode emptyBestData = json.readTree(emptyBestseller.body()).path("data");
		assertThat(emptyBestData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(emptyBestData.path("answer").asString()).contains("chưa có sản phẩm còn hàng nào phát sinh lượt mua");
		assertThat(emptyBestData.path("products").size()).isZero();
		assertThat(emptyBestData.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);

		var lowestRated = postChat("cust-a", "{\"message\":\"top sản phẩm có đánh giá thấp nhất\"}");
		assertThat(lowestRated.statusCode()).isEqualTo(200);
		JsonNode lowData = json.readTree(lowestRated.body()).path("data");
		assertThat(lowData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(lowData.path("answer").asString()).contains("đánh giá thấp nhất");
		assertThat(lowData.path("products").size()).isEqualTo(1);
		assertThat(lowData.at("/products/0/ratingAverage").asDouble()).isEqualTo(1.0);
		assertThat(LAST_PRODUCT_QUERY.get())
				.contains("sort=ratingAverage,asc")
				.contains("minRating=0.1")
				.doesNotContain("q=");

		var threeStarBest = postChat("cust-a", "{\"message\":\"top 5 sản phẩm được đánh giá 3 sao bán chạy nhất\"}");
		assertThat(threeStarBest.statusCode()).isEqualTo(200);
		JsonNode threeData = json.readTree(threeStarBest.body()).path("data");
		assertThat(threeData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(threeData.path("answer").asString()).contains("bán chạy nhất").contains("3 sao");
		assertThat(threeData.path("products").size()).isEqualTo(1);
		assertThat(threeData.at("/products/0/ratingAverage").asDouble()).isEqualTo(3.0);
		assertThat(LAST_PRODUCT_QUERY.get())
				.contains("sort=soldCount,desc")
				.contains("minSoldCount=1")
				.contains("minRating=3.0")
				.doesNotContain("q=");
	}

	@Test
	void handlesPenSkincareFaqPatternsAndGuardsInvertedPriceRange() throws Exception {
		var pen = postChat("cust-a", "{\"message\":\"bút viết dưới 90k\"}");
		assertThat(pen.statusCode()).isEqualTo(200);
		JsonNode penData = json.readTree(pen.body()).path("data");
		assertThat(penData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(penData.path("products").size()).isEqualTo(1);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("q=but").doesNotContain("but%20viet");

		var skincare = postChat("cust-a", "{\"message\":\"mỹ phẩm dưỡng da dưới 300k\"}");
		assertThat(skincare.statusCode()).isEqualTo(200);
		JsonNode skinData = json.readTree(skincare.body()).path("data");
		assertThat(skinData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(skinData.path("products").size()).isEqualTo(1);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("q=duong").doesNotContain("duong%20da");

		var payTimeout = postChat("cust-a", "{\"message\":\"chờ thanh toán tối đa bao lâu?\"}");
		assertThat(payTimeout.statusCode()).isEqualTo(200);
		assertThat(json.readTree(payTimeout.body()).at("/data/tier").asString()).isEqualTo("TIER_1_POLICY");

		var addrMax = postChat("cust-a", "{\"message\":\"số địa chỉ lưu tối đa bao nhiêu?\"}");
		assertThat(addrMax.statusCode()).isEqualTo(200);
		assertThat(json.readTree(addrMax.body()).at("/data/tier").asString()).isEqualTo("TIER_1_POLICY");

		LAST_PRODUCT_QUERY.set(null);
		var invalidBounds = productCatalogClient.searchProducts("dien thoai", null, null, 3_000_000L, 1_000_000L, 5, "priceVnd,desc", "cust-a", "it-req-inv");
		assertThat(invalidBounds).isEmpty();
		assertThat(LAST_PRODUCT_QUERY.get()).isNull();
	}

	@Test
	void listsSessionsRestoresSnapshotsPreservesFullHistoryAndCaps50Sessions() throws Exception {
		// Create session 1 with Tier 2 products + Tier 1 policy citation
		var s1Turn1 = postChat("cust-a", "{\"message\":\"laptop dưới 20 triệu\"}");
		assertThat(s1Turn1.statusCode()).isEqualTo(200);
		String s1 = json.readTree(s1Turn1.body()).at("/data/sessionId").asString();

		var s1Turn2 = postChat("cust-a", "{\"sessionId\":\"" + s1 + "\",\"message\":\"chờ thanh toán bao lâu?\"}");
		assertThat(s1Turn2.statusCode()).isEqualTo(200);

		// Create session 2 so s2 is initially newer than s1
		var s2Turn1 = postChat("cust-a", "{\"message\":\"nhận hàng xong có được đổi trả không?\"}");
		assertThat(s2Turn1.statusCode()).isEqualTo(200);
		String s2 = json.readTree(s2Turn1.body()).at("/data/sessionId").asString();

		var listA = send("GET", "/api/v1/assistant/sessions", "cust-a", null);
		assertThat(listA.statusCode()).isEqualTo(200);
		JsonNode listJson = json.readTree(listA.body());
		assertThat(listJson.at("/data").size()).isEqualTo(2);
		assertThat(listJson.at("/meta/totalItems").asLong()).isEqualTo(2L);
		assertThat(listJson.at("/data/0/sessionId").asString()).isEqualTo(s2);
		assertThat(listJson.at("/data/0/title").asString()).isEqualTo("nhận hàng xong có được đổi trả không?");
		assertThat(listJson.at("/data/0/turnCount").asInt()).isEqualTo(1);
		assertThat(listJson.at("/data/0/expiresAt").isNull()).isTrue();
		assertThat(listJson.at("/data/1/sessionId").asString()).isEqualTo(s1);
		assertThat(listJson.at("/data/1/turnCount").asInt()).isEqualTo(2);

		// Resume old session s1 -> moves back to top of updatedAt DESC list
		var s1Resumed = postChat("cust-a", "{\"sessionId\":\"" + s1 + "\",\"message\":\"số địa chỉ lưu tối đa bao nhiêu?\"}");
		assertThat(s1Resumed.statusCode()).isEqualTo(200);
		var listAAfter = send("GET", "/api/v1/assistant/sessions", "cust-a", null);
		assertThat(json.readTree(listAAfter.body()).at("/data/0/sessionId").asString()).isEqualTo(s1);

		// Detail restores full turn snapshots including products[] and citations[]
		var s1Detail = send("GET", "/api/v1/assistant/sessions/" + s1, "cust-a", null);
		assertThat(s1Detail.statusCode()).isEqualTo(200);
		JsonNode detailData = json.readTree(s1Detail.body()).path("data");
		assertThat(detailData.path("title").asString()).isEqualTo("laptop dưới 20 triệu");
		assertThat(detailData.path("turns").size()).isEqualTo(6);
		assertThat(detailData.at("/turns/1/products/0/productId").asString()).isEqualTo(PROD_IN_STOCK.toString());
		assertThat(detailData.at("/turns/3/citations/0/policyId").asString())
				.isEqualTo("04-thanh-toan-giao-nhan-huy-don#muc-2");

		// Pagination validation & cross-user isolation
		assertThat(send("GET", "/api/v1/assistant/sessions?page=0", "cust-a", null).statusCode()).isEqualTo(400);
		var listB = send("GET", "/api/v1/assistant/sessions", "cust-b", null);
		assertThat(listB.statusCode()).isEqualTo(200);
		assertThat(json.readTree(listB.body()).at("/data").size()).isEqualTo(0);

		// Store >6 turn pairs for viewing while slicing LLM prompt history to maxHistoryTurns=6 (12 messages)
		var firstHistResp = postChat("cust-hist", "{\"message\":\"chờ thanh toán bao lâu?\"}");
		assertThat(firstHistResp.statusCode()).isEqualTo(200);
		String longSessionId = json.readTree(firstHistResp.body()).at("/data/sessionId").asString();
		for (int i = 0; i < 6; i++) {
			assertThat(postChat("cust-hist", "{\"sessionId\":\"" + longSessionId + "\",\"message\":\"laptop dưới 20 triệu\"}")
					.statusCode()).isEqualTo(200);
		}
		var tier3Turn = postChat("cust-hist", "{\"sessionId\":\"" + longSessionId + "\",\"message\":\"nên chọn máy nào phù hợp sinh viên?\"}");
		assertThat(tier3Turn.statusCode()).isEqualTo(200);
		JsonNode geminiPayload = json.readTree(LAST_GEMINI_PAYLOAD.get());
		assertThat(geminiPayload.path("contents").size()).isEqualTo(13); // 12 history msgs (6 pairs) + 1 current turn

		var fullDetail = send("GET", "/api/v1/assistant/sessions/" + longSessionId, "cust-hist", null);
		assertThat(fullDetail.statusCode()).isEqualTo(200);
		assertThat(json.readTree(fullDetail.body()).at("/data/turns").size()).isEqualTo(16); // All 8 pairs kept in DB

		// 50-session cap per user evicts oldest session automatically
		UUID user50 = UUID.randomUUID();
		UUID oldestId = null;
		for (int i = 0; i < 51; i++) {
			var st = store.loadOrCreateSession(null, user50, "CUSTOMER");
			store.appendTurnPair(st.sessionId(), user50, "chat " + i, "reply " + i, "TIER_1_POLICY", false, null, List.of(), List.of(), List.of());
			if (i == 0) {
				oldestId = st.sessionId();
				Thread.sleep(5);
			}
		}
		var page = store.listSessions(user50, "CUSTOMER", 1, 100);
		assertThat(page.totalItems()).isEqualTo(50L);
		UUID finalOldest = oldestId;
		assertThat(page.items()).noneMatch(s -> s.sessionId().equals(finalOldest));
	}

	@Test
	void handlesTopRatedQuestionVariationsAndShopOnlyDisambiguation() throws Exception {
		var topRatedDang = postChat("cust-a", "{\"message\":\"top 5 sản phẩm đang được đánh giá cao nhất là gì\"}");
		assertThat(topRatedDang.statusCode()).isEqualTo(200);
		JsonNode dangData = json.readTree(topRatedDang.body()).path("data");
		assertThat(dangData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(dangData.path("products").size()).isGreaterThan(0);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("sort=ratingAverage,desc").doesNotContain("q=");

		LAST_PRODUCT_QUERY.set(null);
		var topShops = postChat("cust-a", "{\"message\":\"5 shop có đánh giá cao nhất\"}");
		assertThat(topShops.statusCode()).isEqualTo(200);
		JsonNode shopData = json.readTree(topShops.body()).path("data");
		assertThat(shopData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(shopData.path("products").size()).isZero();
		assertThat(shopData.path("answer").asString()).contains("chưa hỗ trợ tìm kiếm hoặc xếp hạng danh sách cửa hàng");
		assertThat(LAST_PRODUCT_QUERY.get()).isNull();
	}

	@Test
	void serializesConcurrentAppendsToSameSessionWithoutDuplicateTurnIndex() throws Exception {
		UUID uid = UUID.randomUUID();
		var state = store.loadOrCreateSession(null, uid, "CUSTOMER");
		var ready = new java.util.concurrent.CountDownLatch(2);
		var go = new java.util.concurrent.CountDownLatch(1);
		try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
			var f1 = pool.submit(() -> {
				ready.countDown();
				go.await();
				store.appendTurnPair(state.sessionId(), uid, "câu 1", "đáp 1", "TIER_1_POLICY", false, null, List.of(), List.of(), List.of());
				return null;
			});
			var f2 = pool.submit(() -> {
				ready.countDown();
				go.await();
				store.appendTurnPair(state.sessionId(), uid, "câu 2", "đáp 2", "TIER_1_POLICY", false, null, List.of(), List.of(), List.of());
				return null;
			});
			ready.await();
			go.countDown();
			f1.get();
			f2.get();
		}
		var loaded = store.getSession(state.sessionId(), uid);
		assertThat(loaded.turns()).hasSize(4);
	}

	@Test
	void handlesGreetingsWithoutLlmAndPreservesDailyQuota() throws Exception {
		// Even when LLM kill-switch is OFF, greetings still answer instantly with suggested prompts
		store.setLlmEnabled(false);

		var hi = postChat("cust-a", "{\"message\":\"Xin chào!\"}");
		assertThat(hi.statusCode()).isEqualTo(200);
		JsonNode hiData = json.readTree(hi.body()).path("data");
		assertThat(hiData.path("tier").asString()).isEqualTo("TIER_1_GREETING");
		assertThat(hiData.path("fallback").asBoolean()).isFalse();
		assertThat(hiData.path("answer").asString()).contains("tôi có thể giúp gì");
		assertThat(hiData.path("products").size()).isZero();
		assertThat(hiData.path("citations").size()).isZero();
		assertThat(hiData.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);
		assertThat(LAST_GEMINI_PAYLOAD.get()).isNull();

		var sellerHi = postChat("seller-1", "{\"message\":\"chào shop\"}");
		assertThat(sellerHi.statusCode()).isEqualTo(200);
		JsonNode sellerData = json.readTree(sellerHi.body()).path("data");
		assertThat(sellerData.path("tier").asString()).isEqualTo("TIER_1_GREETING");
		assertThat(sellerData.path("answer").asString()).contains("Người bán");
		assertThat(sellerData.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);

		Integer quotaUsed = jdbc.queryForObject("SELECT COALESCE(SUM(llm_calls), 0) FROM assistant_daily_quota", Integer.class);
		assertThat(quotaUsed).isZero();
	}

	@Test
	void preventsContextBleedAndPreviousAnswerRepeatOnUnanswerableQuestions() throws Exception {
		// Turn 1: shopping query returning PROD_IN_STOCK
		var turn1 = postChat("cust-a", "{\"message\":\"laptop dưới 20 triệu\"}");
		assertThat(turn1.statusCode()).isEqualTo(200);
		JsonNode t1Data = json.readTree(turn1.body()).path("data");
		String sessionId = t1Data.path("sessionId").asString();
		String prevAnswer = t1Data.path("answer").asString();
		assertThat(t1Data.path("products").size()).isEqualTo(1);

		// Turn 2: unrelated out-of-scope question where mock LLM tries to parrot Turn 1's answer
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"%s","productIds":["%s"],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":90,"candidatesTokenCount":20}}
				""".formatted(prevAnswer, PROD_IN_STOCK));

		var turn2 = postChat("cust-a",
				"{\"sessionId\":\"" + sessionId + "\",\"message\":\"hôm nay thời tiết ở Hà Nội có mưa không?\",\"shownProductIds\":[\"" + PROD_IN_STOCK + "\"]}");
		assertThat(turn2.statusCode()).isEqualTo(200);
		JsonNode t2Data = json.readTree(turn2.body()).path("data");
		assertThat(t2Data.path("answer").asString()).doesNotContain(prevAnswer).contains("chưa có thông tin");
		assertThat(t2Data.path("products").size()).isZero();
		assertThat(t2Data.path("citations").size()).isZero();
		assertThat(t2Data.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);
		// Previous shown product was NOT injected into unrelated weather turn
		assertThat(LAST_GEMINI_PAYLOAD.get()).doesNotContain("Các sản phẩm đang hiển thị trong khung chat");
		assertThat(LAST_GEMINI_PAYLOAD.get()).doesNotContain("Các mục chính sách liên quan đã tra trước");

		// Turn 3: unanswerable question hitting LLM failure -> must NOT dump random/previous policy
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"partial"}]}}]}
				""");
		var turn3 = postChat("cust-a",
				"{\"sessionId\":\"" + sessionId + "\",\"message\":\"công thức làm bánh mì hoa cúc\"}");
		assertThat(turn3.statusCode()).isEqualTo(200);
		JsonNode t3Data = json.readTree(turn3.body()).path("data");
		assertThat(t3Data.path("fallback").asBoolean()).isTrue();
		assertThat(t3Data.path("products").size()).isZero();
		assertThat(t3Data.path("citations").size()).isZero();
		assertThat(t3Data.path("answer").asString()).contains("chưa có thông tin");
	}

	@Test
	void recommendsRelatedProductsWhenCustomerAsksWhatFitsThem() throws Exception {
		// Case A: User is viewing PROD_IN_STOCK and asks for suitable products -> pre-fetches /related
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Dựa trên sản phẩm bạn đang xem, đây là các sản phẩm liên quan đang còn hàng phù hợp để tham khảo:","productIds":["%s","%s"],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":35}}
				""".formatted(PROD_4, PROD_5));

		var withCurrent = postChat("cust-a",
				"{\"message\":\"sản phẩm nào phù hợp với tôi?\",\"currentProductId\":\"" + PROD_IN_STOCK + "\"}");
		assertThat(withCurrent.statusCode()).isEqualTo(200);
		JsonNode curData = json.readTree(withCurrent.body()).path("data");
		assertThat(curData.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(curData.path("fallback").asBoolean()).isFalse();
		assertThat(curData.path("products").size()).isEqualTo(2);
		assertThat(curData.at("/products/0/productId").asString()).isEqualTo(PROD_4.toString());
		assertThat(curData.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);
		assertThat(LAST_GEMINI_PAYLOAD.get()).contains("Sản phẩm khách hàng đang xem trên màn hình");

		// Case B: Fresh session asking generically without product context -> pre-fetches top-rated in-stock products
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Dưới đây là các sản phẩm được đánh giá cao đang còn hàng để bạn tham khảo. Bạn muốn chọn tầm giá nào?","productIds":[],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":110,"candidatesTokenCount":30}}
				""");

		var generic = postChat("cust-a", "{\"message\":\"gợi ý sản phẩm phù hợp với tôi\"}");
		assertThat(generic.statusCode()).isEqualTo(200);
		JsonNode genData = json.readTree(generic.body()).path("data");
		assertThat(genData.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(genData.path("products").size()).isGreaterThan(0);
		assertThat(genData.path("citations").size()).isZero();
		assertThat(genData.path("suggestedPrompts").size()).isGreaterThanOrEqualTo(3);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("sort=ratingAverage,desc").doesNotContain("q=phu");
	}

	@Test
	void personalizesRecommendationsFromCartOrdersAndRecentlyViewedWithoutLeakingPii() throws Exception {
		UUID orderId = UUID.randomUUID();
		CART_STUB_BODY.set("""
				{"data":{"cartId":"%s","groups":[{"seller":{"sellerId":"%s","sellerName":"TechShop"},"items":[
				  {"cartItemId":"%s","productId":"%s","productName":"Bàn phím cơ đang trong giỏ","unitPriceVnd":890000,"quantity":1}
				]}]}}
				""".formatted(UUID.randomUUID(), SELLER_1, UUID.randomUUID(), PROD_6));
		ORDER_LIST_STUB_BODY.set("""
				{"data":[
				  {"orderId":"%s","status":"CONFIRMED","totalAmountVnd":14500000,"firstItem":{"productName":"Laptop Dell 14 đã mua"}}
				],"meta":{}}
				""".formatted(orderId));
		ORDER_DETAIL_STUB_BODY.set("""
				{"data":{"orderId":"%s","status":"CONFIRMED","items":[
				  {"orderItemId":"%s","productId":"%s","productName":"Laptop Dell 14 đã mua","unitPriceVnd":14500000,"quantity":1}
				],"shippingAddress":{
				  "recipientName":"Nguyen Van Secret","recipientPhone":"0988111222","addressDetail":"123 Secret Street"
				}}}
				""".formatted(orderId, UUID.randomUUID(), PROD_IN_STOCK));

		// Gemini returns plain text without explicit productIds -> orchestrator must still attach personalized related cards and strip citations
		GEMINI_OVERRIDE_REPLY.set("""
				{"candidates":[{"finishReason":"STOP","content":{"parts":[
				  {"functionCall":{"name":"answer","args":{"text":"Dựa trên giỏ hàng và đơn hàng gần đây của bạn, dưới đây là các sản phẩm liên quan đang còn hàng:","productIds":[],"policyIds":["02-tim-kiem-san-pham-danh-gia#muc-1"]}}}
				]}}],"usageMetadata":{"promptTokenCount":140,"candidatesTokenCount":35}}
				""");

		var resp = postChat("cust-a",
				"{\"message\":\"gợi ý sản phẩm phù hợp với tôi\",\"recentlyViewedProductIds\":[\"" + PROD_5 + "\"]}");
		assertThat(resp.statusCode()).isEqualTo(200);
		JsonNode data = json.readTree(resp.body()).path("data");
		assertThat(data.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(data.path("fallback").asBoolean()).isFalse();
		assertThat(data.path("citations").size()).isZero();
		// Excludes PROD_6 (in cart) & PROD_IN_STOCK (already purchased), returns related PROD_4 / PROD_5
		assertThat(data.path("products").size()).isGreaterThan(0);
		for (JsonNode card : data.path("products")) {
			assertThat(card.path("productId").asString()).isNotEqualTo(PROD_6.toString());
			assertThat(card.path("productId").asString()).isNotEqualTo(PROD_IN_STOCK.toString());
		}

		// User Bearer JWT propagated to cart-service & order-service, ZERO shippingAddress PII sent to Gemini
		assertThat(LAST_CART_AUTH.get()).isEqualTo("Bearer cust-a");
		assertThat(LAST_ORDER_AUTH.get()).isEqualTo("Bearer cust-a");
		assertThat(LAST_GEMINI_PAYLOAD.get())
				.contains("Bàn phím cơ đang trong giỏ")
				.contains("Laptop Dell 14 đã mua")
				.doesNotContain("Nguyen Van Secret")
				.doesNotContain("0988111222")
				.doesNotContain("123 Secret Street");

		// SELLER recommendation must NOT call customer cart/order endpoints
		LAST_CART_AUTH.set(null);
		LAST_ORDER_AUTH.set(null);
		var sellerResp = postChat("seller-1", "{\"message\":\"gợi ý sản phẩm phù hợp với tôi\"}");
		assertThat(sellerResp.statusCode()).isEqualTo(200);
		assertThat(LAST_CART_AUTH.get()).isNull();
		assertThat(LAST_ORDER_AUTH.get()).isNull();
	}

	@Test
	void cleanupJobPurgesOnlyStaleBucketsQuotasExpiredAndOrphanedEmptySessions() throws Exception {
		long nowMinute = java.time.Instant.now().getEpochSecond() / 60L;
		jdbc.update("INSERT INTO user_rate_limit_buckets (user_id, window_minute, request_count) VALUES (?, ?, 3)",
				CUSTOMER_A, nowMinute - 180);
		jdbc.update("INSERT INTO user_rate_limit_buckets (user_id, window_minute, request_count) VALUES (?, ?, 1)",
				CUSTOMER_A, nowMinute);

		java.time.LocalDate todayGmt7 = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
		jdbc.update("INSERT INTO assistant_daily_quota (user_id, usage_date, llm_calls) VALUES (?, ?, 12)",
				CUSTOMER_A, java.sql.Date.valueOf(todayGmt7.minusDays(45)));
		jdbc.update("INSERT INTO assistant_daily_quota (user_id, usage_date, llm_calls) VALUES (?, ?, 2)",
				CUSTOMER_A, java.sql.Date.valueOf(todayGmt7));

		// Active session with turns older than 2 hours -> MUST be preserved
		var activeResp = postChat("cust-a", "{\"message\":\"phí vận chuyển trên sàn tính thế nào?\"}");
		assertThat(activeResp.statusCode()).isEqualTo(200);
		JsonNode activeData = json.readTree(activeResp.body()).path("data");
		assertThat(activeData.path("tier").asString()).isEqualTo("TIER_1_POLICY");
		assertThat(activeData.path("answer").asString()).contains("0 VND");
		UUID activeSessionId = UUID.fromString(activeData.path("sessionId").asString());
		jdbc.update("UPDATE chat_sessions SET updated_at = NOW() - INTERVAL '3 hours' WHERE session_id = ?", activeSessionId);

		// Expired session -> MUST be purged
		UUID expiredSessionId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO chat_sessions (session_id, owner_user_id, account_type, shown_product_ids, created_at, updated_at, expires_at)
				VALUES (?, ?, 'CUSTOMER', '[]', NOW() - INTERVAL '4 hours', NOW() - INTERVAL '4 hours', NOW() - INTERVAL '1 hour')
				""", expiredSessionId, CUSTOMER_A);

		// Stale orphaned 0-turn session (2 hours old) -> MUST be purged
		UUID staleEmptySessionId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO chat_sessions (session_id, owner_user_id, account_type, shown_product_ids, created_at, updated_at, expires_at)
				VALUES (?, ?, 'CUSTOMER', '[]', NOW() - INTERVAL '2 hours', NOW() - INTERVAL '2 hours', NULL)
				""", staleEmptySessionId, CUSTOMER_A);

		// Fresh 0-turn session (5 minutes old, inside 1h grace) -> MUST be preserved
		UUID freshEmptySessionId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO chat_sessions (session_id, owner_user_id, account_type, shown_product_ids, created_at, updated_at, expires_at)
				VALUES (?, ?, 'CUSTOMER', '[]', NOW() - INTERVAL '5 minutes', NOW() - INTERVAL '5 minutes', NULL)
				""", freshEmptySessionId, CUSTOMER_A);

		CleanupStats stats = cleanupJob.runCleanupNow();
		assertThat(stats.deletedRateLimitBuckets()).isEqualTo(1);
		assertThat(stats.deletedDailyQuotas()).isEqualTo(1);
		assertThat(stats.deletedExpiredSessions()).isEqualTo(1);
		assertThat(stats.deletedEmptySessions()).isEqualTo(1);

		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_rate_limit_buckets WHERE window_minute = ?", Integer.class, nowMinute))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM assistant_daily_quota WHERE usage_date = ?", Integer.class, java.sql.Date.valueOf(todayGmt7)))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_sessions WHERE session_id = ?", Integer.class, activeSessionId))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_sessions WHERE session_id = ?", Integer.class, freshEmptySessionId))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_sessions WHERE session_id = ?", Integer.class, expiredSessionId))
				.isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_sessions WHERE session_id = ?", Integer.class, staleEmptySessionId))
				.isZero();
	}

	@Test
	void executesRoleScopedOwnToolsEndToEndWithJwtPropagationAndZeroPiiLeak() throws Exception {
		UUID orderId = UUID.randomUUID();
		UUID checkoutId = UUID.randomUUID();
		ORDER_LIST_STUB_BODY.set("""
				{"data":[{"orderId":"%s","checkoutSessionId":"%s","status":"PACKING","totalAmountVnd":650000,"itemCount":1,"seller":{"sellerName":"TechShop"}}],"meta":{"totalItems":1}}
				""".formatted(orderId, checkoutId));
		ORDER_DETAIL_STUB_BODY.set("""
				{"data":{"orderId":"%s","checkoutSessionId":"%s","status":"PACKING","totalAmountVnd":650000,
				"items":[{"productId":"%s","productName":"Chuột không dây","unitPriceVnd":650000,"quantity":1}],
				"shippingAddress":{"recipientName":"Hidden Name","recipientPhone":"0912345678","addressDetail":"42 Secret Rd"}}}
				""".formatted(orderId, checkoutId, PROD_5));

		// Customer round 1: calls get_my_orders + attempts forbidden get_seller_wallet; round 2: answers with live PACKING status
		GEMINI_REPLY_QUEUE.add("""
				{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
				  {"functionCall":{"id":"c_o1","name":"get_my_orders","args":{"limit":3}}},
				  {"functionCall":{"id":"c_o2","name":"get_my_order_detail","args":{"orderId":"%s"}}},
				  {"functionCall":{"id":"c_x1","name":"get_seller_wallet","args":{}}}
				]}}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":30}}
				""".formatted(orderId));
		GEMINI_REPLY_QUEUE.add("""
				{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
				  {"functionCall":{"id":"c_a1","name":"answer","args":{"text":"Đơn hàng gần nhất của bạn (Chuột không dây, 650.000đ) đang ở trạng thái **PACKING** (Đang đóng gói).","productIds":[],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":150,"candidatesTokenCount":30}}
				""");

		var custResp = postChat("cust-a", "{\"message\":\"đơn hàng mới nhất của tôi đang ở trạng thái nào?\"}");
		assertThat(custResp.statusCode()).isEqualTo(200);
		JsonNode custData = json.readTree(custResp.body()).path("data");
		assertThat(custData.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(custData.path("fallback").asBoolean()).isFalse();
		assertThat(custData.path("answer").asString()).contains("PACKING");
		assertThat(custData.path("citations").size()).isZero();
		assertThat(LAST_ORDER_AUTH.get()).isEqualTo("Bearer cust-a");
		assertThat(LAST_FINANCE_AUTH.get()).isNull();
		assertThat(LAST_GEMINI_PAYLOAD.get())
				.contains("Chuột không dây")
				.contains("forbidden_role")
				.doesNotContain("Hidden Name")
				.doesNotContain("0912345678")
				.doesNotContain("42 Secret Rd");

		// Seller round 1: calls get_seller_wallet + attempts forbidden get_my_cart; round 2: answers with wallet balance
		LAST_CART_AUTH.set(null);
		FINANCE_WALLET_STUB_BODY.set("""
				{"data":{"pendingBalanceVnd":500000,"availableBalanceVnd":2400000,"totalWithdrawnVnd":1000000,"minWithdrawalVnd":10000,"canWithdraw":true,"isFrozen":false,"isSimulated":true}}
				""");
		GEMINI_REPLY_QUEUE.add("""
				{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
				  {"functionCall":{"id":"s_w1","name":"get_seller_wallet","args":{}}},
				  {"functionCall":{"id":"s_x1","name":"get_my_cart","args":{}}}
				]}}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":25}}
				""");
		GEMINI_REPLY_QUEUE.add("""
				{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
				  {"functionCall":{"id":"s_a1","name":"answer","args":{"text":"Số dư khả dụng hiện tại của bạn là **2.400.000đ** và số dư chờ quyết toán là **500.000đ** (chế độ mô phỏng).","productIds":[],"policyIds":[]}}}
				]}}],"usageMetadata":{"promptTokenCount":150,"candidatesTokenCount":30}}
				""");

		var sellerResp = postChat("seller-1", "{\"message\":\"xem số dư ví hiện tại của tôi\"}");
		assertThat(sellerResp.statusCode()).isEqualTo(200);
		JsonNode sellerData = json.readTree(sellerResp.body()).path("data");
		assertThat(sellerData.path("tier").asString()).isEqualTo("TIER_3_LLM");
		assertThat(sellerData.path("fallback").asBoolean()).isFalse();
		assertThat(sellerData.path("answer").asString()).contains("2.400.000đ");
		assertThat(sellerData.path("citations").size()).isZero();
		assertThat(LAST_FINANCE_AUTH.get()).isEqualTo("Bearer seller-1");
		assertThat(LAST_CART_AUTH.get()).isNull();
	}

	private HttpResponse<String> postChat(String token, String jsonBody) throws Exception {
		return send("POST", "/api/v1/assistant/chat", token, jsonBody);
	}

	private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
		HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
				.header("Content-Type", "application/json")
				.header("X-Request-Id", "it-req-1");
		if (token != null) {
			req.header("Authorization", "Bearer " + token);
		}
		HttpRequest.BodyPublisher pub = body == null ? HttpRequest.BodyPublishers.noBody()
				: HttpRequest.BodyPublishers.ofString(body);
		req.method(method, pub);
		return HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static void registerSession(
			String token, UUID userId, String accountType, String accountStatus, String userStatus, boolean active) {
		SESSIONS.put("Bearer " + token, """
				{"data":{"userId":"%s","accountType":"%s","accountStatus":"%s","userStatus":"%s",
				"accessMode":"FULL","authzVersion":1,"roles":["%s"],"permissions":[],"sessionActive":%s}}
				""".formatted(userId, accountType, accountStatus, userStatus, accountType, active));
	}

	private static HttpServer startIdentityStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/internal/v1/identity/auth/authorization-context", exchange -> {
				int status = 200;
				String body;
				if (!"assistant-service-test-token-0123456789abcd"
						.equals(exchange.getRequestHeaders().getFirst("X-Service-Token"))) {
					status = 401;
					body = "{\"error\":{\"code\":\"UNAUTHENTICATED\"}}";
				}
				else {
					body = SESSIONS.get(exchange.getRequestHeaders().getFirst("Authorization"));
					if (body == null) {
						status = 401;
						body = "{\"error\":{\"code\":\"UNAUTHENTICATED\"}}";
					}
				}
				replyJson(exchange, status, body);
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startProductStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
			server.createContext("/categories", exchange -> {
				LAST_PRODUCT_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				String body = """
						{"data":[
						  {"categoryId":"%s","categoryName":"Máy tính & Thiết bị điện tử","status":"VISIBLE"},
						  {"categoryId":"%s","categoryName":"Điện thoại & Phụ kiện","status":"VISIBLE"}
						]}
						""".formatted(CAT_ELECTRONICS, CAT_PHONE);
				replyJson(exchange, 200, body);
			});
			server.createContext("/products", exchange -> {
				LAST_PRODUCT_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				String query = exchange.getRequestURI().getRawQuery();
				LAST_PRODUCT_QUERY.set(query);
				String path = exchange.getRequestURI().getPath();
				if (path.endsWith("/related")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Tai nghe có dây USB-C","priceVnd":179000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"},
							  {"productId":"%s","productName":"Chuột không dây","priceVnd":349000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}
							]}
							""".formatted(PROD_4, SELLER_1, PROD_5, SELLER_1));
					return;
				}
				if (path.endsWith("/alternatives")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Laptop Dell 14","priceVnd":14500000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}
							]}
							""".formatted(PROD_IN_STOCK, SELLER_1));
					return;
				}
				if (path.equals("/products/" + PROD_IN_STOCK)
						|| path.equals("/products/" + PROD_4)
						|| path.equals("/products/" + PROD_5)
						|| path.equals("/products/" + PROD_6)) {
					int active = DETAIL_IN_FLIGHT.incrementAndGet();
					DETAIL_MAX_CONCURRENT.accumulateAndGet(active, Math::max);
					try {
						long delay = DETAIL_DELAY_MS.get();
						if (delay > 0) {
							try {
								Thread.sleep(delay);
							}
							catch (InterruptedException ignored) {
								Thread.currentThread().interrupt();
							}
						}
						String pid = path.substring("/products/".length());
						replyJson(exchange, 200, """
								{"data":{"productId":"%s","productName":"Sản phẩm test","priceVnd":150000,"stockStatus":"IN_STOCK","availableQuantity":5,"seller":{"sellerId":"%s","sellerName":"TechShop"}}}
								""".formatted(pid, SELLER_1));
					}
					finally {
						DETAIL_IN_FLIGHT.decrementAndGet();
					}
					return;
				}
				if (query != null && query.contains("q=chuot%20va%20ban%20phim")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Laptop Dell 14","priceVnd":14500000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"},
							  {"productId":"%s","productName":"Tai nghe có dây USB-C","priceVnd":179000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"},
							  {"productId":"%s","productName":"Chuột không dây","priceVnd":349000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"},
							  {"productId":"%s","productName":"Bàn phím cơ","priceVnd":890000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}
							],"meta":{}}
							""".formatted(PROD_IN_STOCK, SELLER_1, PROD_4, SELLER_1, PROD_5, SELLER_1, PROD_6, SELLER_1));
					return;
				}
				if (query != null && query.contains("q=but%20viet")) {
					replyJson(exchange, 200, "{\"data\":[],\"meta\":{}}");
					return;
				}
				if (query != null && query.contains("q=but")) {
					replyJson(exchange, 200, """
							{"data":[{"productId":"%s","productName":"Bút gel mực đen","priceVnd":59000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"BookShop"}],"meta":{}}
							""".formatted(PROD_4, SELLER_1));
					return;
				}
				if (query != null && query.contains("q=my%20pham%20duong%20da")) {
					replyJson(exchange, 200, "{\"data\":[],\"meta\":{}}");
					return;
				}
				if (query != null && query.contains("q=duong")) {
					replyJson(exchange, 200, """
							{"data":[{"productId":"%s","productName":"Kem dưỡng ẩm 50ml","priceVnd":229000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"BeautyShop"}],"meta":{}}
							""".formatted(PROD_5, SELLER_1));
					return;
				}
				if (query != null && query.contains("q=tai%20nghe") && query.contains("categoryId=" + CAT_ELECTRONICS)) {
					replyJson(exchange, 200, "{\"data\":[],\"meta\":{}}");
					return;
				}
				if (query != null && query.contains("q=tai%20nghe")) {
					replyJson(exchange, 200, """
							{"data":[{"productId":"%s","productName":"Tai nghe có dây USB-C","priceVnd":179000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}],"meta":{}}
							""".formatted(PROD_4, SELLER_1));
					return;
				}
				if (query != null && query.contains("maxPriceVnd=100000")) {
					replyJson(exchange, 200, "{\"data\":[],\"meta\":{}}");
					return;
				}
				if (query != null && query.contains("sort=ratingAverage,asc") && query.contains("minRating=0.1")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Sản phẩm chưa đánh giá","priceVnd":59000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","ratingAverage":0.0,"ratingCount":0,"soldCount":0},
							  {"productId":"%s","productName":"Lót chuột 1 sao","priceVnd":99000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","ratingAverage":1.0,"ratingCount":1,"soldCount":3}
							],"meta":{}}
							""".formatted(PROD_4, SELLER_1, PROD_5, SELLER_1));
					return;
				}
				if (query != null && query.contains("sort=soldCount,desc") && query.contains("minSoldCount=1") && query.contains("minRating=3.0")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Wi-Fi 5 sao","priceVnd":650000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","ratingAverage":5.0,"ratingCount":2,"soldCount":4},
							  {"productId":"%s","productName":"Đèn ngủ 3 sao","priceVnd":249000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","ratingAverage":3.0,"ratingCount":1,"soldCount":3}
							],"meta":{}}
							""".formatted(PROD_IN_STOCK, SELLER_1, PROD_6, SELLER_1));
					return;
				}
				if (query != null && query.contains("sort=soldCount,desc") && query.contains("minSoldCount=1")) {
					replyJson(exchange, 200, """
							{"data":[
							  {"productId":"%s","productName":"Laptop Dell 14","priceVnd":14500000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","ratingAverage":4.8,"ratingCount":12,"soldCount":6},
							  {"productId":"%s","productName":"Sản phẩm chưa bán","priceVnd":200000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop","soldCount":0}
							],"meta":{}}
							""".formatted(PROD_IN_STOCK, SELLER_1, PROD_4, SELLER_1));
					return;
				}
				String body = """
						{"data":[
						  {"productId":"%s","productName":"Laptop Dell 14","priceVnd":14500000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"},
						  {"productId":"%s","productName":"Laptop Hết Hàng","priceVnd":12000000,"stockStatus":"OUT_OF_STOCK","sellerId":"%s","sellerName":"TechShop"},
						  {"productId":"%s","productName":"Laptop 30tr","priceVnd":30000000,"stockStatus":"IN_STOCK","sellerId":"%s","sellerName":"TechShop"}
						],"meta":{}}
						""".formatted(
								PROD_IN_STOCK, SELLER_1,
								PROD_OUT_OF_STOCK, SELLER_1, PROD_OVER_BUDGET, SELLER_1);
				replyJson(exchange, 200, body);
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startCartStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/api/v1/cart", exchange -> {
				LAST_CART_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				replyJson(exchange, 200, CART_STUB_BODY.get());
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startOrderStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/api/v1/orders/me", exchange -> {
				LAST_ORDER_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				String path = exchange.getRequestURI().getPath();
				if (path.equals("/api/v1/orders/me")) {
					replyJson(exchange, 200, ORDER_LIST_STUB_BODY.get());
				}
				else {
					replyJson(exchange, 200, ORDER_DETAIL_STUB_BODY.get());
				}
			});
			server.createContext("/api/v1/orders/seller/orders", exchange -> {
				LAST_ORDER_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				replyJson(exchange, 200, SELLER_ORDER_LIST_STUB_BODY.get());
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startPaymentStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/api/v1/payments/by-checkout", exchange -> {
				LAST_PAYMENT_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				replyJson(exchange, 200, PAYMENT_STUB_BODY.get());
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startFinanceStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/api/v1/finance/seller", exchange -> {
				LAST_FINANCE_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
				String path = exchange.getRequestURI().getPath();
				if (path.endsWith("/wallet")) {
					replyJson(exchange, 200, FINANCE_WALLET_STUB_BODY.get());
				}
				else {
					replyJson(exchange, 200, "{\"data\":[],\"meta\":{\"totalItems\":0}}");
				}
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static HttpServer startGeminiStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/v1beta/models/", exchange -> {
				LAST_GEMINI_PAYLOAD.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				String queued = GEMINI_REPLY_QUEUE.poll();
				String override = queued != null ? queued : GEMINI_OVERRIDE_REPLY.get();
				String body = override != null ? override : """
						{"candidates":[{"finishReason":"STOP","content":{"parts":[
						  {"functionCall":{"name":"answer","args":{"text":"Tôi chưa tìm thấy thông tin chính sách phù hợp cho câu hỏi này.","productIds":[],"policyIds":[]}}}
						]}}],"usageMetadata":{"promptTokenCount":80,"candidatesTokenCount":20}}
						""";
				replyJson(exchange, 200, body);
			});
			server.start();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
			return server;
		}
		catch (IOException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	private static void replyJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
			throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		try (var out = exchange.getResponseBody()) {
			out.write(bytes);
		}
		exchange.close();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class DatabaseInfra {
		@Bean
		@ServiceConnection
		PostgreSQLContainer postgres() {
			return new PostgreSQLContainer("postgres:16-alpine");
		}
	}
}
