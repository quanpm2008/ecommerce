package com.example.assistant_service;

import static org.assertj.core.api.Assertions.assertThat;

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

		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			GeminiAssistantClient client = new GeminiAssistantClient(
					RestClient.builder(), props, catalog, bm25, executor, JSON);

			AssistantPrincipal principal = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "user-jwt-123");
			ParsedQuery hints = new ParsedQuery("laptop", null, null, null, 15_000_000L, "createdAt,desc", true, true);
			LlmRequest request = new LlmRequest(
					principal, "req-1", "tư vấn laptop dưới 15 triệu và hủy đơn", List.of(), List.of(), List.of(),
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

		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			GeminiAssistantClient client = new GeminiAssistantClient(
					RestClient.builder(), props, catalog, bm25, executor, JSON);
			AssistantPrincipal principal = new AssistantPrincipal(UUID.randomUUID(), "CUSTOMER", "ACTIVE", "user-jwt");
			ParsedQuery hints = new ParsedQuery("", null, null, null, null, "createdAt,desc", true, false);
			LlmRequest request = new LlmRequest(
					principal, "req-retry", "chính sách sàn", List.of(), List.of(), List.of(),
					hints, List.of(), List.of(), Set.of("PUBLIC"), System.nanoTime() + 8_000_000_000L, null);

			LlmResult result = client.generateAnswer(request);

			assertThat(result.success()).isTrue();
			assertThat(result.answerText()).contains("Đã trả lời sau khi thử lại");
			assertThat(calls.get()).isEqualTo(2);
		}
	}

	private static AssistantProperties defaultProps(String productUrl, String geminiUrl) {
		return new AssistantProperties(
				new AssistantProperties.Clients("", productUrl, 1000, 1500, 2000),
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

	private record HttpReply(int status, String body) {}
}
