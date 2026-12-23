package com.example.order_service.client;

import java.util.List;
import java.util.UUID;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(name = "identity-service", contextId = "orderAdminIdentity",
		url = "${order.identity.base-url:http://localhost:8083}")
public interface OrderAdminIdentityClient {
	@PostMapping("/api/v1/identity/admin/customers/lookup")
	Envelope customers(@RequestBody CustomerLookup lookup, @RequestHeader("Authorization") String bearer);

	record CustomerLookup(List<UUID> customerIds) {}
	record Envelope(List<User> data) {}
	record User(UUID userId, String fullName, String email) {}
}
