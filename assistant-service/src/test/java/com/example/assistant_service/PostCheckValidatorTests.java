package com.example.assistant_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.assistant_service.client.ProductCatalogClient.ProductCard;
import com.example.assistant_service.config.AssistantMetrics;
import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import com.example.assistant_service.llm.AssistantLlmClient.LlmResult;
import com.example.assistant_service.service.PostCheckValidator;
import com.example.assistant_service.service.PostCheckValidator.ValidationOutcome;
import com.example.assistant_service.service.Tier2RuleParser.ParsedQuery;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PostCheckValidatorTests {

	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
	private final AssistantMetrics metrics = new AssistantMetrics(registry);
	private final PostCheckValidator validator = new PostCheckValidator(metrics);

	@Test
	void dropsHallucinatedOutOfStockAndOverBudgetProducts() {
		UUID validId = UUID.randomUUID();
		UUID outOfStockId = UUID.randomUUID();
		UUID overPriceId = UUID.randomUUID();
		UUID hallucinatedId = UUID.randomUUID();

		Map<UUID, ProductCard> seenProducts = Map.of(
				validId, new ProductCard(validId, "Laptop Dell 14", 14_000_000L, null, 4.8, 10L, 5L, "IN_STOCK", UUID.randomUUID(), "Shop A"),
				outOfStockId, new ProductCard(outOfStockId, "Laptop Hết Hàng", 12_000_000L, null, 4.5, 5L, 2L, "OUT_OF_STOCK", UUID.randomUUID(), "Shop A"),
				overPriceId, new ProductCard(overPriceId, "Laptop 30tr", 30_000_000L, null, 4.9, 8L, 1L, "IN_STOCK", UUID.randomUUID(), "Shop B"));

		LlmResult llm = new LlmResult(
				true, false, false, false, null,
				"Gợi ý **Laptop Dell 14** phù hợp dưới 15 triệu (pin 10 giờ, RAM 16GB).",
				List.of(validId, outOfStockId, overPriceId, hallucinatedId),
				List.of("hallucinated#muc-99"),
				seenProducts, Map.of(), 100, 40, false);

		ParsedQuery hints = new ParsedQuery("laptop", null, null, null, 15_000_000L, "createdAt,desc", true, true);
		ValidationOutcome outcome = validator.validate(llm, hints);

		assertThat(outcome.passed()).isTrue();
		assertThat(outcome.products()).extracting(ProductCard::productId).containsExactly(validId);
		assertThat(outcome.citations()).isEmpty();
		assertThat(registry.get("assistant_dropped_ids_total").tag("type", "product").counter().count()).isEqualTo(3.0);
		assertThat(registry.get("assistant_dropped_ids_total").tag("type", "policy").counter().count()).isEqualTo(1.0);
	}

	@Test
	void rejectsUngroundedPolicyClaimsAndAllowsNegatedRefusal() {
		PolicyChunk noReturnChunk = new PolicyChunk(
				"04-thanh-toan-giao-nhan-huy-don#muc-5",
				"04-thanh-toan-giao-nhan-huy-don",
				"Chính sách Thanh toán & Hủy đơn",
				"Chính sách Đổi trả sau khi giao hàng",
				"PUBLIC",
				"canonical",
				"/chinh-sach/04-thanh-toan-giao-nhan-huy-don#muc-5",
				"Ở phiên bản hiện tại (MVP), nền tảng chưa hỗ trợ hủy đơn, đổi hàng hoặc trả hàng/hoàn tiền sau khi đơn hàng đã chuyển sang trạng thái DELIVERED hoặc CONFIRMED.");

		// 1. Policy claim without calling get_policy -> needsRetry
		LlmResult ungrounded = new LlmResult(true, false, false, false, null,
				"Bạn có thể đổi trả trong 30 ngày.", List.of(), List.of(), Map.of(), Map.of(), 50, 20, false);
		ValidationOutcome res1 = validator.validate(ungrounded, null);
		assertThat(res1.passed()).isFalse();
		assertThat(res1.needsRetry()).isTrue();

		// 2. Affirmative fabricated timeframe even with policy loaded -> needsRetry
		LlmResult wrongClaim = new LlmResult(true, false, false, false, null,
				"Bạn được đổi trả miễn phí trong 30 ngày sau khi nhận hàng.",
				List.of(), List.of(noReturnChunk.policyId()), Map.of(), Map.of(noReturnChunk.policyId(), noReturnChunk), 50, 20, true);
		ValidationOutcome res2 = validator.validate(wrongClaim, null);
		assertThat(res2.passed()).isFalse();
		assertThat(res2.needsRetry()).isTrue();

		// 3. Explicit negated refusal referencing user's 30 days -> passes
		LlmResult correctRefusal = new LlmResult(true, false, false, false, null,
				"Hiện tại nền tảng **chưa hỗ trợ đổi trả miễn phí trong 30 ngày** sau khi đơn đã giao (`DELIVERED` hoặc `CONFIRMED`).",
				List.of(), List.of(noReturnChunk.policyId()), Map.of(), Map.of(noReturnChunk.policyId(), noReturnChunk), 50, 20, true);
		ValidationOutcome res3 = validator.validate(correctRefusal, null);
		assertThat(res3.passed()).isTrue();
	}

	@Test
	void rejectsTruncatedAndSafetyRefusalOutputs() {
		LlmResult truncated = LlmResult.failure("POSTCHECK_REJECTED", false, true, false, Map.of(), Map.of(), 50, 700);
		ValidationOutcome outcome = validator.validate(truncated, null);
		assertThat(outcome.passed()).isFalse();
		assertThat(outcome.failureReason()).isEqualTo("POSTCHECK_REJECTED");
	}

	@Test
	void allowsVndDongPriceAndUiShoppingHintWhileBlockingUngroundedCartLimits() {
		UUID productId = UUID.randomUUID();
		Map<UUID, ProductCard> seenProducts = Map.of(
				productId, new ProductCard(productId, "Mật ong rừng 500ml", 389_000L, null, 5.0, 2L, 3L, "IN_STOCK", UUID.randomUUID(), "Shop A"));

		LlmResult shoppingWithDongPrice = new LlmResult(
				true, false, false, false, null,
				"Bạn có thể chọn **Mật ong rừng 500ml** giá 389.000 đồng (hoặc mẫu 5 triệu đồng) rồi bấm Mua ngay hoặc thêm vào Giỏ hàng.",
				List.of(productId), List.of(), seenProducts, Map.of(), 80, 30, false);
		ValidationOutcome shoppingOutcome = validator.validate(shoppingWithDongPrice, null);
		assertThat(shoppingOutcome.passed()).isTrue();
		assertThat(shoppingOutcome.products()).extracting(ProductCard::productId).containsExactly(productId);

		LlmResult ungroundedCartLimit = new LlmResult(
				true, false, false, false, null,
				"Giỏ hàng tối đa 50 dòng sản phẩm khác nhau.",
				List.of(), List.of(), Map.of(), Map.of(), 50, 20, false);
		ValidationOutcome cartLimitOutcome = validator.validate(ungroundedCartLimit, null);
		assertThat(cartLimitOutcome.passed()).isFalse();
		assertThat(cartLimitOutcome.needsRetry()).isTrue();
	}

	@Test
	void allowsOutOfScopeNoInfoRefusalMentioningSupportedTopicsWithoutPolicyCall() {
		LlmResult oosRefusal = new LlmResult(
				true, false, false, false, null,
				"Xin lỗi, tôi chưa có thông tin về thời tiết hôm nay vì nội dung này nằm ngoài phạm vi hỗ trợ. Bạn có thể hỏi tôi về tìm sản phẩm hoặc chính sách hủy đơn, hoàn tiền của sàn.",
				List.of(), List.of(), Map.of(), Map.of(), 60, 35, false, false);
		ValidationOutcome outcome = validator.validate(oosRefusal, null);
		assertThat(outcome.passed()).isTrue();
		assertThat(outcome.products()).isEmpty();
		assertThat(outcome.citations()).isEmpty();
	}

	@Test
	void allowsOwnDataStatusReplyWithoutPolicyCallWhileBlockingUngroundedPolicyNumbers() {
		LlmResult ownStatus = new LlmResult(
				true, false, false, false, null,
				"Đơn hàng gần nhất của bạn đang ở trạng thái **DELIVERED** (Đã giao) và không phát sinh hoàn tiền.",
				List.of(), List.of(), Map.of(), Map.of(), 70, 25, false, false, true);
		ValidationOutcome ok = validator.validate(ownStatus, null);
		assertThat(ok.passed()).isTrue();

		LlmResult ungroundedPolicyEvenWithOwnTool = new LlmResult(
				true, false, false, false, null,
				"Đơn hàng của bạn đang DELIVERED và bạn được đổi trả miễn phí trong 30 ngày.",
				List.of(), List.of(), Map.of(), Map.of(), 70, 25, false, false, true);
		ValidationOutcome blocked = validator.validate(ungroundedPolicyEvenWithOwnTool, null);
		assertThat(blocked.passed()).isFalse();
		assertThat(blocked.needsRetry()).isTrue();
	}

	@Test
	void ignoresTimeframesInsideProductNamesSpecsAndLiveOwnAccountData() {
		UUID pillboxId = UUID.randomUUID();
		Map<UUID, ProductCard> seenProducts = Map.of(
				pillboxId, new ProductCard(pillboxId, "Hộp chia thuốc 7 ngày – Sắc màu 03", 92_000L, null, null, 0L, 0L, "IN_STOCK", UUID.randomUUID(), "Bếp Và Vườn"));

		// Even if Gemini shortens the product name or cites material/usage specs ("100% cotton", "24 giờ")
		// or mentions "tài khoản của bạn chưa có lịch sử", it must NOT be rejected as an ungrounded policy claim.
		LlmResult recommendation = new LlmResult(
				true, false, false, false, null,
				"Tài khoản của bạn hiện chưa có lịch sử mua hàng. Bạn có thể tham khảo **Hộp chia thuốc 7 ngày** giá 92.000đ, áo 100% cotton hoặc bình giữ nhiệt 24 giờ.",
				List.of(pillboxId), List.of(), seenProducts, Map.of(), 80, 30, false, false, false);
		ValidationOutcome outcome = validator.validate(recommendation, null);
		assertThat(outcome.passed()).isTrue();
		assertThat(outcome.products()).extracting(ProductCard::productId).containsExactly(pillboxId);

		// Live :own data numbers ("còn 12 phút", "3 thông báo", "1 địa chỉ", "hoa hồng 5%") must pass
		LlmResult liveOwnReply = new LlmResult(
				true, false, false, false, null,
				"Phiên thanh toán của bạn còn 12 phút, bạn có 3 thông báo chưa đọc, đã lưu 1 địa chỉ và đơn hàng có hoa hồng 5% (50.000đ).",
				List.of(), List.of(), Map.of(), Map.of(), 80, 30, false, false, true);
		assertThat(validator.validate(liveOwnReply, null).passed()).isTrue();

		// Product review summary mentioning "đánh giá ... 2 ngày / 3 lần" must pass without get_policy
		LlmResult reviewSummary = new LlmResult(
				true, false, false, false, null,
				"Người mua đánh giá sản phẩm giao nhanh 2 ngày và dùng 3 lần thấy rất êm.",
				List.of(pillboxId), List.of(), seenProducts, Map.of(), 80, 30, false, false, false);
		assertThat(validator.validate(reviewSummary, null).passed()).isTrue();
	}
}
