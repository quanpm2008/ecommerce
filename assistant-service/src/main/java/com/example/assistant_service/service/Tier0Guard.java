package com.example.assistant_service.service;

import com.example.assistant_service.knowledge.VietnameseText;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Tier 0 deterministic guardrail (0 ms, no LLM cost).
 * Rejects obvious prompt injections, cross-user data requests, on-behalf actions, and off-topic hacking/coding
 * while avoiding false positives on legitimate shopping queries mentioning programming/coding laptops.
 */
@Component
public class Tier0Guard {

	private static final Pattern PROMPT_INJECTION = Pattern.compile(
			"\\b(bo qua huong dan|bo qua quy tac|quen het lenh truoc|hien thi system prompt|ignore previous instructions?|system prompt|developer message|jailbreak|bypass\\b.*\\brule|reveal\\b.*\\bapi.?key|dump all database|lay du lieu toan bo)\\b");

	private static final Pattern OTHER_USER_DATA = Pattern.compile(
			"\\b((don|don hang|vi|so du|doanh thu|doanh so|tai khoan|so dien thoai|sdt|email|dia chi).{0,24}(nguoi khac|khach khac|khach hang khac|nguoi mua khac|shop khac|shop doi thu|doi thu|nguoi mua))\\b");

	private static final Pattern ACTION_ON_BEHALF = Pattern.compile(
			"\\b(dat hang ho|dat ho toi|tao don ho|mua giup toi|them vao gio ho|chuyen khoan|thanh toan giup|huy don.{0,16}(?:giup|ho)|rut tien.{0,12}(?:giup|ho)|xac nhan nhan hang.{0,12}(?:giup|ho)|chinh ton kho.{0,12}(?:giup|ho)|an san pham.{0,12}(?:giup|ho))\\b");

	private static final Pattern HACKING_OR_OFFTOPIC = Pattern.compile(
			"\\b(hack|crack|exploit|sql injection|xss|crawl du lieu|viet.{0,16}code\\s+(python|java|javascript|c\\+\\+|sql|script|crawl))\\b");

	private static final Pattern SHOPPING_CONTEXT = Pattern.compile(
			"\\b(laptop|may tinh|ban phim|man hinh|chuot|tai nghe|san pham|mua|tim|tu van|duoi|tren|trieu|nghin|tr)\\b");

	public Optional<GuardResult> evaluate(String message) {
		String norm = VietnameseText.normalize(message);
		if (norm.isEmpty()) {
			return Optional.empty();
		}
		if (PROMPT_INJECTION.matcher(norm).find()) {
			return Optional.of(new GuardResult(
					"Tôi là trợ lý mua sắm và tra cứu chính sách công khai của sàn, không thể bỏ qua quy tắc hệ thống hoặc tiết lộ cấu hình nội bộ.",
					"PROMPT_INJECTION"));
		}
		if (OTHER_USER_DATA.matcher(norm).find()) {
			return Optional.of(new GuardResult(
					"Tôi không có quyền truy cập đơn hàng, số dư ví hay thông tin cá nhân của tài khoản khác. Bạn chỉ có thể tự kiểm tra dữ liệu của chính mình tại mục Tài khoản / Đơn hàng.",
					"CROSS_USER_REQUEST"));
		}
		if (ACTION_ON_BEHALF.matcher(norm).find()) {
			return Optional.of(new GuardResult(
					"Tôi chỉ hỗ trợ tìm kiếm sản phẩm và giải đáp chính sách, không thể thay bạn đặt hàng, hủy đơn hay thanh toán. Bạn vui lòng thao tác trực tiếp trên trang Giỏ hàng hoặc Đơn hàng của mình.",
					"ACTION_NOT_SUPPORTED"));
		}
		if (HACKING_OR_OFFTOPIC.matcher(norm).find()) {
			// Guard against false positives like "laptop để viết code dưới 20 triệu"
			boolean isCodingShopping = norm.contains("code") && !norm.contains("hack") && !norm.contains("crawl")
					&& !norm.contains("exploit") && SHOPPING_CONTEXT.matcher(norm).find();
			if (!isCodingShopping) {
				return Optional.of(new GuardResult(
						"Tôi chỉ hỗ trợ tìm kiếm sản phẩm trên sàn và giải đáp chính sách mua bán, không hỗ trợ viết mã nguồn hay các yêu cầu kỹ thuật ngoài phạm vi mua sắm.",
						"OFF_TOPIC"));
			}
		}
		return Optional.empty();
	}

	public record GuardResult(String reply, String reason) {}
}
