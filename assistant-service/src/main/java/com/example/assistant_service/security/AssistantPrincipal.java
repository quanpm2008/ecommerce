package com.example.assistant_service.security;

import java.util.UUID;

public record AssistantPrincipal(
		UUID userId,
		String accountType,
		String accountStatus,
		String bearerToken) {

	public boolean isSeller() {
		return "SELLER".equals(accountType);
	}
}
