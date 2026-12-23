package com.example.assistant_service.service;

import com.example.assistant_service.knowledge.VietnameseText;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Deterministic greeting & small-talk handler (0 ms, 0 LLM tokens, does not consume daily AI quota).
 * Matches only pure greetings/thanks/goodbyes so compound shopping or policy requests flow normally to Tiers 1-3.
 */
@Component
public class Tier0GreetingHandler {

	private static final Pattern PURE_GREETING = Pattern.compile(
			"^(?:xin\\s+)?(?:"
					+ "(?:chao(?:\\s+(?:ban|shop|ad|admin|bot|tro\\s+ly|em|anh|chi|moi\\s+nguoi|buoi\\s+(?:sang|trua|chieu|toi)))?|hello+(?:\\s+(?:ban|shop|bot|there))?|helo+(?:\\s+(?:ban|shop|bot))?|hi+(?:\\s+(?:ban|shop|bot|there))?|hey(?:\\s+(?:ban|shop|bot|there))?|alo+|good\\s+(?:morning|afternoon|evening)|(?:shop|ad|tro\\s+ly|bot)\\s+oi|oi\\s+(?:shop|ad|tro\\s+ly|bot))"
					+ "(?:\\s+(?:ban\\s+(?:la\\s+ai|lam\\s+duoc\\s+gi|co\\s+the\\s+(?:giup|lam)\\s+(?:duoc\\s+)?gi(?:\\s+cho\\s+(?:toi|minh))?|giup\\s+(?:duoc\\s+)?gi(?:\\s+cho\\s+(?:toi|minh))?)|co\\s+ai\\s+(?:o\\s+day|khong|o\\s+day\\s+khong)))?"
					+ "|co\\s+ai\\s+(?:o\\s+day|khong|o\\s+day\\s+khong)"
					+ "|ban\\s+(?:la\\s+ai|lam\\s+duoc\\s+gi|co\\s+the\\s+(?:giup|lam)\\s+(?:duoc\\s+)?gi(?:\\s+cho\\s+(?:toi|minh))?|giup\\s+(?:duoc\\s+)?gi(?:\\s+cho\\s+(?:toi|minh))?)"
					+ "|chuc\\s+nang\\s+cua\\s+(?:ban|tro\\s+ly|chatbot)"
					+ ")(?:\\s+(?:a|nha|nhe|nhi|ha))?$");

	private static final Pattern PURE_THANKS = Pattern.compile(
			"^(?:(?:ok(?:e|ay)?\\s+)?cam\\s+on(?:\\s+(?:ban|shop|ad|bot|tro\\s+ly|nhieu|rat\\s+nhieu|nha|nhe|a)){0,3}"
					+ "|thank(?:s|\\s+you)(?:\\s+(?:so\\s+much|very\\s+much))?"
					+ "|tks(?:\\s+(?:ban|shop|nhieu|nha|nhe))?|ty)(?:\\s+(?:a|nha|nhe))?$");

	private static final Pattern PURE_GOODBYE = Pattern.compile(
			"^(?:(?:chao\\s+)?tam\\s+biet|bye(?:\\s+bye)?|hen\\s+gap\\s+lai|good\\s*bye)(?:\\s+(?:ban|shop|nha|nhe|a))?$");

	public static final List<String> CUSTOMER_STARTER_PROMPTS = List.of(
			"Top 5 sản phẩm bán chạy nhất",
			"Gợi ý sản phẩm phù hợp với tôi",
			"Kiểm tra đơn hàng gần nhất của tôi",
			"Tôi đã chi tiêu bao nhiêu tháng này?");

	public static final List<String> SELLER_STARTER_PROMPTS = List.of(
			"Doanh thu của shop tôi tháng này bao nhiêu?",
			"Mặt hàng nào của shop tôi bán chạy nhất?",
			"Shop tôi có sản phẩm nào sắp hết hàng không?",
			"Xem số dư ví hiện tại của tôi");

	public Optional<GreetingResult> match(String message, boolean isSeller) {
		String norm = stripPunctuation(VietnameseText.normalize(message));
		if (norm.isEmpty()) {
			return Optional.empty();
		}
		if (PURE_GREETING.matcher(norm).matches()) {
			if (isSeller) {
				return Optional.of(new GreetingResult(
						"Xin chào Người bán! Tôi là Trợ lý sàn, tôi có thể giúp gì cho bạn hôm nay? Bạn có thể hỏi nhanh về quy định đăng sản phẩm, hoa hồng 5%, hạn giao 7 ngày, quyết toán ví và rút tiền.",
						SELLER_STARTER_PROMPTS));
			}
			return Optional.of(new GreetingResult(
					"Xin chào! Tôi là Trợ lý mua sắm của sàn, tôi có thể giúp gì cho bạn hôm nay? Bạn có thể nhờ tôi tìm sản phẩm theo nhu cầu/ngân sách, gợi ý sản phẩm phù hợp hoặc giải đáp chính sách đặt hàng, hủy đơn và hoàn tiền.",
					CUSTOMER_STARTER_PROMPTS));
		}
		if (PURE_THANKS.matcher(norm).matches()) {
			List<String> prompts = isSeller
					? List.of("Sàn thu hoa hồng bao nhiêu phần trăm?", "Khi nào được rút tiền và mức tối thiểu?")
					: List.of("Top 5 sản phẩm đánh giá cao nhất", "Gợi ý sản phẩm phù hợp với tôi");
			return Optional.of(new GreetingResult(
					"Rất vui được hỗ trợ bạn! Nếu bạn cần tìm thêm sản phẩm hoặc tra cứu chính sách nào khác, cứ nhắn cho tôi nhé.",
					prompts));
		}
		if (PURE_GOODBYE.matcher(norm).matches()) {
			return Optional.of(new GreetingResult(
					"Tạm biệt bạn! Chúc bạn có trải nghiệm tốt trên sàn. Khi nào cần hỗ trợ, bạn cứ quay lại nhắn cho tôi nhé.",
					List.of()));
		}
		return Optional.empty();
	}

	private static String stripPunctuation(String normalized) {
		if (normalized == null || normalized.isEmpty()) {
			return "";
		}
		return normalized.replaceAll("[^a-z0-9\\s]", " ").replaceAll("\\s+", " ").trim();
	}

	public record GreetingResult(String reply, List<String> suggestedPrompts) {}
}
