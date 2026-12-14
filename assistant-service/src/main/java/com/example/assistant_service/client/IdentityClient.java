package com.example.assistant_service.client;

import com.example.assistant_service.common.web.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(
		name = "identity-service",
		contextId = "assistantIdentity",
		url = "${assistant.clients.identity-url:}",
		configuration = IdentityFeignConfiguration.class)
public interface IdentityClient {
	@PostMapping("/internal/v1/identity/auth/authorization-context")
	ApiResponse<IdentityGateway.AuthorizationContext> authorizationContext(
			@RequestHeader("Authorization") String authorization,
			@RequestHeader("X-Service-Token") String serviceToken);
}
