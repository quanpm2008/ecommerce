package com.example.assistant_service.llm;

import com.example.assistant_service.client.ProductCatalogClient.CategorySummary;
import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.dto.AssistantDtos.TurnView;
import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface AssistantLlmClient {

	LlmResult generateAnswer(LlmRequest request);

	record LlmRequest(
			AssistantPrincipal principal,
			String requestId,
			String redactedMessage,
			List<TurnView> redactedHistory,
			List<ProductCard> shownProducts,
			List<CategorySummary> categories,
			ParsedQuery parsedHints,
			List<ProductCard> prefetchedProducts,
			List<PolicyChunk> prefetchedPolicies,
			Set<String> allowedAudiences,
			long deadlineNanos,
			String correctiveFeedback) {}

	record LlmResult(
			boolean success,
			boolean timedOut,
			boolean truncated,
			boolean refused,
			String errorReason,
			String answerText,
			List<UUID> claimedProductIds,
			List<String> claimedPolicyIds,
			Map<UUID, ProductCard> seenProductsById,
			Map<String, PolicyChunk> seenPoliciesById,
			int inputTokens,
			int outputTokens,
			boolean policyToolCalled) {

		public static LlmResult failure(String reason, boolean timedOut, boolean truncated, boolean refused,
				Map<UUID, ProductCard> seenProducts, Map<String, PolicyChunk> seenPolicies, int inTokens, int outTokens) {
			return new LlmResult(false, timedOut, truncated, refused, reason, "", List.of(), List.of(),
					seenProducts, seenPolicies, inTokens, outTokens, !seenPolicies.isEmpty());
		}
	}
}
