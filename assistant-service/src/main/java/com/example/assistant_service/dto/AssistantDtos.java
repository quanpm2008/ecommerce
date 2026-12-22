package com.example.assistant_service.dto;

import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AssistantDtos {

	private AssistantDtos() {}

	public record ChatRequest(
			UUID sessionId,
			@NotBlank(message = "Message must not be blank")
			String message,
			@Size(max = 10, message = "Maximum 10 shownProductIds")
			List<UUID> shownProductIds,
			UUID currentProductId,
			@Size(max = 10, message = "Maximum 10 recentlyViewedProductIds")
			List<UUID> recentlyViewedProductIds) {}

	public record ChatResponse(
			UUID sessionId,
			String tier,
			boolean fallback,
			String fallbackReason,
			String answer,
			List<ProductCard> products,
			List<PolicyCitation> citations,
			List<String> suggestedPrompts) {

		public ChatResponse {
			products = products == null ? List.of() : List.copyOf(products);
			citations = citations == null ? List.of() : List.copyOf(citations);
			suggestedPrompts = suggestedPrompts == null ? List.of() : List.copyOf(suggestedPrompts);
		}
	}

	public record PolicyCitation(String policyId, String title, String url) {}

	public record SessionDetailResponse(
			UUID sessionId,
			String title,
			String accountType,
			List<UUID> shownProductIds,
			Instant createdAt,
			Instant updatedAt,
			Instant expiresAt,
			List<TurnView> turns) {}

	public record SessionSummaryResponse(
			UUID sessionId,
			String title,
			String accountType,
			String lastMessagePreview,
			int turnCount,
			Instant createdAt,
			Instant updatedAt,
			Instant expiresAt) {}

	public record TurnView(
			String role,
			String content,
			String tier,
			boolean fallback,
			String fallbackReason,
			List<ProductCard> products,
			List<PolicyCitation> citations,
			Instant createdAt) {}
}
