package com.example.assistant_service.llm;

import com.example.assistant_service.client.CustomerActivityClient.ActivityItem;
import com.example.assistant_service.client.ProductCatalogClient.CategorySummary;
import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.client.ProductCatalogClient.ProductDetail;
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

	record PersonalizationContext(
			List<ActivityItem> cartItems,
			List<ActivityItem> purchasedItems,
			List<ProductCard> recentlyViewed) {

		public static final PersonalizationContext EMPTY = new PersonalizationContext(List.of(), List.of(), List.of());

		public boolean isEmpty() {
			return (cartItems == null || cartItems.isEmpty())
					&& (purchasedItems == null || purchasedItems.isEmpty())
					&& (recentlyViewed == null || recentlyViewed.isEmpty());
		}
	}

	record LlmRequest(
			AssistantPrincipal principal,
			String requestId,
			String redactedMessage,
			List<TurnView> redactedHistory,
			ProductDetail currentProduct,
			List<ProductCard> shownProducts,
			PersonalizationContext personalization,
			List<CategorySummary> categories,
			ParsedQuery parsedHints,
			List<ProductCard> prefetchedProducts,
			List<PolicyChunk> prefetchedPolicies,
			Set<String> allowedAudiences,
			long deadlineNanos,
			String correctiveFeedback) {

		public LlmRequest(
				AssistantPrincipal principal,
				String requestId,
				String redactedMessage,
				List<TurnView> redactedHistory,
				ProductDetail currentProduct,
				List<ProductCard> shownProducts,
				List<CategorySummary> categories,
				ParsedQuery parsedHints,
				List<ProductCard> prefetchedProducts,
				List<PolicyChunk> prefetchedPolicies,
				Set<String> allowedAudiences,
				long deadlineNanos,
				String correctiveFeedback) {
			this(principal, requestId, redactedMessage, redactedHistory, currentProduct, shownProducts,
					PersonalizationContext.EMPTY, categories, parsedHints, prefetchedProducts, prefetchedPolicies,
					allowedAudiences, deadlineNanos, correctiveFeedback);
		}
	}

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
			boolean policyToolCalled,
			boolean explicitPolicyToolCalled,
			boolean ownDataToolCalled) {

		public LlmResult(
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
			this(success, timedOut, truncated, refused, errorReason, answerText, claimedProductIds, claimedPolicyIds,
					seenProductsById, seenPoliciesById, inputTokens, outputTokens, policyToolCalled, policyToolCalled, false);
		}

		public LlmResult(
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
				boolean policyToolCalled,
				boolean explicitPolicyToolCalled) {
			this(success, timedOut, truncated, refused, errorReason, answerText, claimedProductIds, claimedPolicyIds,
					seenProductsById, seenPoliciesById, inputTokens, outputTokens, policyToolCalled, explicitPolicyToolCalled, false);
		}

		public static LlmResult failure(String reason, boolean timedOut, boolean truncated, boolean refused,
				Map<UUID, ProductCard> seenProducts, Map<String, PolicyChunk> seenPolicies, int inTokens, int outTokens) {
			return failure(reason, timedOut, truncated, refused, seenProducts, seenPolicies, inTokens, outTokens, false);
		}

		public static LlmResult failure(String reason, boolean timedOut, boolean truncated, boolean refused,
				Map<UUID, ProductCard> seenProducts, Map<String, PolicyChunk> seenPolicies,
				int inTokens, int outTokens, boolean explicitPolicyToolCalled) {
			return new LlmResult(false, timedOut, truncated, refused, reason, "", List.of(), List.of(),
					seenProducts, seenPolicies, inTokens, outTokens,
					explicitPolicyToolCalled || !seenPolicies.isEmpty(), explicitPolicyToolCalled, false);
		}
	}
}
