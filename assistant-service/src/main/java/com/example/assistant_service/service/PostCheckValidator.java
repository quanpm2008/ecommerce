package com.example.assistant_service.service;

import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.config.AssistantMetrics;
import com.example.assistant_service.dto.AssistantDtos.PolicyCitation;
import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import com.example.assistant_service.knowledge.VietnameseText;
import com.example.assistant_service.llm.AssistantLlmClient.LlmResult;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Six-layer post-check & grounding validator (REQ-AST-005, REQ-AST-006).
 */
@Component
public class PostCheckValidator {

	private static final int MAX_RECOMMENDED_PRODUCTS = 5;
	private static final int MAX_CITATIONS = 3;

	private static final Pattern HARDWARE_SPEC = Pattern.compile(
			"\\b(?:\\d+(?:[.,]\\d+)?\\s*(?:gb|tb|mb|mah|wh|w|hz|inch|kg|g|cm|mm|vnd|trieu|tr|nghin|ngan|k|d)|(?:\\d+(?:[.,]\\d{3})+|\\d{4,}|\\d+(?:[.,]\\d+)?\\s*(?:trieu|tr|nghin|ngan))\\s*dong|(?:pin|su dung|thoi luong(?: pin)?)\\s+\\d+(?:[.,]\\d+)?\\s*gio)\\b");

	private static final Pattern STRICT_POLICY_TOPIC = Pattern.compile(
			"\\b(huy don|hoan tien|doi tra|tra hang|bao hanh|hoa hong|rut tien|mat khau|quyet toan|banned|disabled)\\b");

	private static final Pattern RETURN_OR_WARRANTY_TOPIC = Pattern.compile(
			"\\b(doi tra|tra hang|bao hanh)\\b");

	private static final Pattern POLICY_NUMBER_CONTEXT = Pattern.compile(
			"\\b(toi da|toi thieu|gioi han|trong vong|thoi han|chinh sach|quy dinh|huy don|hoan tien|doi tra|tra hang|bao hanh|hoa hong|rut tien|gio hang|quy dinh danh gia|dieu kien danh gia|viet danh gia|sua danh gia|mat khau|quyet toan|xac nhan|tu dong)\\b");

	private static final Pattern TIMEFRAME_OR_PCT = Pattern.compile(
			"\\b(\\d+)\\s*(ngay|phut|gio|lan|dia chi|thong bao|dong|don vi|ky tu|tep|video|%|bps)\\b");

	private static final Pattern NEGATION_PREFIX = Pattern.compile(
			"\\b(khong|chua|cam|khong the|chua ho tro|khong ho tro|khong ap dung|khong duoc)\\b");

	private static final Pattern NO_INFO_OR_OUT_OF_SCOPE = Pattern.compile(
			"\\b(chua co thong tin|khong co thong tin|chua tim thay thong tin|ngoai pham vi|khong ho tro chu de|chua ho tro chu de)\\b");

	private final AssistantMetrics metrics;

	public PostCheckValidator(AssistantMetrics metrics) {
		this.metrics = metrics;
	}

	public ValidationOutcome validate(LlmResult llm, ParsedQuery parsedHints) {
		if (!llm.success()) {
			String reason = llm.timedOut() ? "TIMEOUT"
					: (llm.errorReason() == null ? "LLM_ERROR" : llm.errorReason());
			return ValidationOutcome.fail(reason, false, null);
		}

		// 1. Verify product IDs against tool outputs, stock status, and user hard price constraints
		List<ProductCard> verifiedProducts = new ArrayList<>();
		Set<UUID> seenOrder = new LinkedHashSet<>(llm.claimedProductIds());
		int droppedProducts = 0;
		for (UUID id : seenOrder) {
			ProductCard card = llm.seenProductsById().get(id);
			if (card == null || !card.isInStock() || violatesPrice(card, parsedHints)) {
				droppedProducts++;
				continue;
			}
			if (verifiedProducts.size() < MAX_RECOMMENDED_PRODUCTS) {
				verifiedProducts.add(card);
			}
		}
		metrics.recordDroppedId("product", droppedProducts);

		// 2. Verify policy IDs against retrieved BM25 chunks
		List<PolicyCitation> verifiedCitations = new ArrayList<>();
		Set<String> seenPolicyIds = new LinkedHashSet<>(llm.claimedPolicyIds());
		int droppedPolicies = 0;
		for (String policyId : seenPolicyIds) {
			PolicyChunk chunk = llm.seenPoliciesById().get(policyId);
			if (chunk == null) {
				droppedPolicies++;
				continue;
			}
			if (verifiedCitations.size() < MAX_CITATIONS) {
				verifiedCitations.add(new PolicyCitation(chunk.policyId(), chunk.sectionTitle(), chunk.url()));
			}
		}
		metrics.recordDroppedId("policy", droppedPolicies);

		String sanitizedText = sanitizeOutput(llm.answerText());
		if (sanitizedText.isBlank()) {
			return ValidationOutcome.fail("POSTCHECK_REJECTED", false, null);
		}

		// 3. Policy consistency & contradiction verification (exclude real product names like "Hộp chia thuốc 7 ngày")
		PolicyAudit audit = auditPolicyText(
				sanitizedText, llm.seenPoliciesById(), llm.seenProductsById().values(),
				llm.policyToolCalled(), llm.ownDataToolCalled());
		if (!audit.passed()) {
			return ValidationOutcome.fail("POSTCHECK_REJECTED", true, audit.feedback());
		}

		if (verifiedCitations.isEmpty() && audit.mentionsPolicy() && !llm.seenPoliciesById().isEmpty()) {
			llm.seenPoliciesById().values().stream()
					.limit(2)
					.map(c -> new PolicyCitation(c.policyId(), c.sectionTitle(), c.url()))
					.forEach(verifiedCitations::add);
		}

		return new ValidationOutcome(true, false, null, null, sanitizedText, verifiedProducts, verifiedCitations);
	}

	public static boolean violatesPrice(ProductCard card, ParsedQuery parsedHints) {
		if (card.priceVnd() == null || parsedHints == null) {
			return false;
		}
		if (parsedHints.maxPriceVnd() != null && card.priceVnd() > parsedHints.maxPriceVnd()) {
			return true;
		}
		return parsedHints.minPriceVnd() != null && card.priceVnd() < parsedHints.minPriceVnd();
	}

	private static PolicyAudit auditPolicyText(
			String text,
			java.util.Map<String, PolicyChunk> seenPolicies,
			java.util.Collection<ProductCard> seenProducts,
			boolean policyToolCalled,
			boolean ownDataToolCalled) {
		String norm = VietnameseText.normalize(text);
		if (seenProducts != null) {
			for (ProductCard card : seenProducts) {
				if (card != null && card.productName() != null && !card.productName().isBlank()) {
					String normName = VietnameseText.normalize(card.productName());
					if (normName.length() >= 4) {
						norm = norm.replace(normName, " ");
					}
				}
			}
		}
		String withoutSpecs = HARDWARE_SPEC.matcher(norm).replaceAll(" ");
		boolean mentionsPolicy = STRICT_POLICY_TOPIC.matcher(withoutSpecs).find();
		Matcher timeMatcher = TIMEFRAME_OR_PCT.matcher(withoutSpecs);

		List<String> extractedNumbers = new ArrayList<>();
		while (timeMatcher.find()) {
			int start = Math.max(0, timeMatcher.start() - 50);
			int end = Math.min(withoutSpecs.length(), timeMatcher.end() + 30);
			String contextWindow = withoutSpecs.substring(start, end);
			String prefixWindow = withoutSpecs.substring(Math.max(0, timeMatcher.start() - 40), timeMatcher.end());
			// Ignore non-policy numbers (e.g. "Hộp chia thuốc 7 ngày", "100% cotton", "bình giữ nhiệt 24 giờ")
			// and user-echoed timeframes inside explicit negation ("chua ho tro ... 30 ngay")
			if (POLICY_NUMBER_CONTEXT.matcher(contextWindow).find()
					&& !NEGATION_PREFIX.matcher(prefixWindow).find()) {
				extractedNumbers.add(timeMatcher.group(1) + " " + timeMatcher.group(2));
			}
		}

		if (extractedNumbers.isEmpty() && NO_INFO_OR_OUT_OF_SCOPE.matcher(withoutSpecs).find()) {
			return new PolicyAudit(true, false, null);
		}

		// When the turn answered from live :own account tools (remaining checkout minutes, unread notifications,
		// saved addresses, cart line counts, order commission/status), allow live numbers while still blocking
		// fabricated return/warranty policy timeframes (e.g. "đổi trả miễn phí trong 30 ngày").
		if (ownDataToolCalled && (!policyToolCalled || seenPolicies.isEmpty())) {
			boolean fabricatedReturnClaim = RETURN_OR_WARRANTY_TOPIC.matcher(withoutSpecs).find()
					&& !extractedNumbers.isEmpty();
			if (!fabricatedReturnClaim) {
				return new PolicyAudit(true, false, null);
			}
		}

		if ((mentionsPolicy || !extractedNumbers.isEmpty()) && (!policyToolCalled || seenPolicies.isEmpty())) {
			return new PolicyAudit(false, mentionsPolicy,
					"Bạn bắt buộc phải gọi `get_policy` trước khi nêu bất kỳ quy định hoặc thời hạn nào.");
		}

		if (!seenPolicies.isEmpty()) {
			String combinedPolicy = seenPolicies.values().stream()
					.map(c -> VietnameseText.normalize(c.sectionTitle() + " " + c.body()))
					.collect(Collectors.joining(" "));

			for (String claim : extractedNumbers) {
				if (!matchesPolicyClaim(claim, combinedPolicy)) {
					return new PolicyAudit(false, true,
							"Thời hạn/con số '" + claim + "' không có trong mục chính sách đã đọc. Chỉ nêu đúng số liệu từ `get_policy`.");
				}
			}

			// Contradiction check for MVP post-delivery return policy (WD-07)
			if (combinedPolicy.contains("chua ho tro") && combinedPolicy.contains("delivered")
					&& (withoutSpecs.contains("duoc doi tra") || withoutSpecs.contains("ho tro doi tra"))
					&& !NEGATION_PREFIX.matcher(withoutSpecs).find()) {
				return new PolicyAudit(false, true,
						"Chính sách MVP hiện chưa hỗ trợ đổi trả/hoàn tiền sau khi đơn đã DELIVERED hoặc CONFIRMED.");
			}
		}

		return new PolicyAudit(true, mentionsPolicy, null);
	}

	private static boolean matchesPolicyClaim(String claim, String combinedPolicy) {
		if (combinedPolicy.contains(claim)) {
			return true;
		}
		if ("24 gio".equals(claim) && combinedPolicy.contains("24 gio")) {
			return true;
		}
		if ("1 ngay".equals(claim) && combinedPolicy.contains("24 gio")) {
			return true;
		}
		if ("5 %".equals(claim) && (combinedPolicy.contains("5%") || combinedPolicy.contains("500 bps"))) {
			return true;
		}
		String digitsOnly = claim.replaceAll("[^0-9]", "");
		return !digitsOnly.isEmpty() && combinedPolicy.contains(digitsOnly);
	}

	public static String sanitizeOutput(String raw) {
		if (raw == null) {
			return "";
		}
		String noHtml = raw.replaceAll("<[^>]+>", "");
		// Strip markdown pipe tables if model violated system instruction
		String[] lines = noHtml.split("\\R");
		StringBuilder sb = new StringBuilder();
		for (String line : lines) {
			String trimmed = line.trim();
			if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
				continue;
			}
			sb.append(line).append('\n');
		}
		return sb.toString().trim();
	}

	public record ValidationOutcome(
			boolean passed,
			boolean needsRetry,
			String failureReason,
			String retryFeedback,
			String sanitizedText,
			List<ProductCard> products,
			List<PolicyCitation> citations) {

		public static ValidationOutcome fail(String reason, boolean needsRetry, String feedback) {
			return new ValidationOutcome(false, needsRetry, reason, feedback, "", List.of(), List.of());
		}
	}

	private record PolicyAudit(boolean passed, boolean mentionsPolicy, String feedback) {}
}
