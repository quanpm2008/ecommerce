package com.example.assistant_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.assistant_service.client.ProductCatalogClient;
import com.example.assistant_service.repository.AssistantStore;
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
	private static final AtomicReference<String> LAST_GEMINI_PAYLOAD = new AtomicReference<>();
	private static final AtomicReference<String> GEMINI_OVERRIDE_REPLY = new AtomicReference<>();
	private static final java.util.concurrent.atomic.AtomicLong DETAIL_DELAY_MS = new java.util.concurrent.atomic.AtomicLong(0L);
	private static final java.util.concurrent.atomic.AtomicInteger DETAIL_IN_FLIGHT = new java.util.concurrent.atomic.AtomicInteger(0);
	private static final java.util.concurrent.atomic.AtomicInteger DETAIL_MAX_CONCURRENT = new java.util.concurrent.atomic.AtomicInteger(0);

	private static final HttpServer IDENTITY_STUB = startIdentityStub();
	private static final HttpServer PRODUCT_STUB = startProductStub();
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

	@DynamicPropertySource
	static void registerProperties(DynamicPropertyRegistry registry) {
		registry.add("assistant.clients.identity-url", () -> "http://127.0.0.1:" + IDENTITY_STUB.getAddress().getPort());
		registry.add("assistant.clients.product-url", () -> "http://127.0.0.1:" + PRODUCT_STUB.getAddress().getPort());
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
		LAST_GEMINI_PAYLOAD.set(null);
		GEMINI_OVERRIDE_REPLY.set(null);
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

		var bestseller = postChat("cust-a", "{\"message\":\"5 sản phẩm bán chạy nhất\"}");
		assertThat(bestseller.statusCode()).isEqualTo(200);
		JsonNode bestData = json.readTree(bestseller.body()).path("data");
		assertThat(bestData.path("tier").asString()).isEqualTo("TIER_2_RULE");
		assertThat(bestData.path("answer").asString()).contains("chưa hỗ trợ xếp hạng theo số lượng bán chạy");
		assertThat(bestData.path("products").size()).isGreaterThan(0);
		assertThat(LAST_PRODUCT_QUERY.get()).contains("sort=ratingAverage,desc").doesNotContain("q=5");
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

	private static HttpServer startGeminiStub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/v1beta/models/", exchange -> {
				LAST_GEMINI_PAYLOAD.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				String override = GEMINI_OVERRIDE_REPLY.get();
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
