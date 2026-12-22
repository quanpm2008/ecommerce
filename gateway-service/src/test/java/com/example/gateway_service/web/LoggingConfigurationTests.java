package com.example.gateway_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.gateway_service.support.GatewayClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"eureka.client.enabled=false", "spring.main.banner-mode=off",
		"app.environment=logging-fixture", "app.release=fixture-release"
})
@ActiveProfiles("observability-json")
@ExtendWith(OutputCaptureExtension.class)
class LoggingConfigurationTests {
	@LocalServerPort
	int port;

	@Test
	void logsOneStructuredAuditWithStatusAndRequestIdButWithoutRawInput(CapturedOutput output) throws Exception {
		var response = new GatewayClient(port).get("/api/v1/path-privacy-marker?q=query-privacy-marker",
				"X-Request-Id", "json-audit-fixture");
		assertThat(response.statusCode()).isEqualTo(404);
		var mapper = JsonMapper.builder().build();
		var records = output.getOut().lines().filter(line -> line.startsWith("{"))
				.map(mapper::readTree)
				.filter(line -> "gateway.access".equals(line.path("logger_name").asText()))
				.filter(line -> "json-audit-fixture".equals(line.path("requestId").asText()))
				.toList();
		assertThat(records).hasSize(1);
		var audit = records.getFirst();
		assertThat(audit.path("status").isIntegralNumber()).isTrue();
		assertThat(audit.path("status").asInt()).isEqualTo(404);
		assertThat(audit.path("path").asText()).isEqualTo("<unmatched>");
		assertThat(audit.path("durationMs").isIntegralNumber()).isTrue();
		assertThat(audit.path("service").asText()).isEqualTo("gateway-service");
		assertThat(output.getAll()).doesNotContain("path-privacy-marker", "query-privacy-marker");
	}
}
