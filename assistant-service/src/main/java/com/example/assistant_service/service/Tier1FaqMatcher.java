package com.example.assistant_service.service;

import com.example.assistant_service.dto.AssistantDtos.PolicyCitation;
import com.example.assistant_service.knowledge.KnowledgeLoader;
import com.example.assistant_service.knowledge.KnowledgeLoader.Tier1Rule;
import com.example.assistant_service.knowledge.VietnameseText;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Tier 1 deterministic FAQ matcher over canonical policy rules, strictly filtered by user audience.
 * Defers multi-intent messages (containing shopping/comparison/price cues) to Tier 3.
 */
@Component
public class Tier1FaqMatcher {

	private static final Pattern MULTI_INTENT_OR_COMPLEX = Pattern.compile(
			"\\b(tim|mua(?!\\s+(?:ngay|ban|vua\\s+ban))|laptop|dien thoai|tai nghe|chuot|ban phim|duoi\\s+\\d|tren\\s+\\d|so sanh|nen chon|tu van|goi y|tai sao|cua toi|ban than|banned|muon\\s+tinh|tinh giup|cai thu|thu nhat|thu hai|thu ba|con hang|het hang|sap het hang|san pham nay|mau nay|mau vua)\\b");

	private final KnowledgeLoader loader;

	public Tier1FaqMatcher(KnowledgeLoader loader) {
		this.loader = loader;
	}

	public Optional<MatchResult> match(String message, Set<String> allowedAudiences) {
		String norm = VietnameseText.normalize(message);
		if (norm.isEmpty() || allowedAudiences == null || allowedAudiences.isEmpty()) {
			return Optional.empty();
		}
		if (MULTI_INTENT_OR_COMPLEX.matcher(norm).find() && containsPriceOrProductCue(norm)) {
			return Optional.empty();
		}
		if (norm.contains("tinh giup") || norm.contains("banned") || norm.contains("muon")
				|| norm.contains("cua toi") || norm.contains("cua minh")
				|| norm.contains("cua shop") || norm.contains("shop toi") || norm.contains("shop minh")
				|| norm.contains("don hang gan nhat") || norm.contains("don gan nhat")
				|| norm.contains("gio hang toi") || norm.contains("gio hang hien tai")
				|| norm.contains("toan bo gio hang") || norm.contains("vi toi")
				|| norm.contains("lich su rut tien") || norm.contains("lich su giao dich")
				|| norm.contains("lich su mua hang") || norm.contains("don cho giao")
				|| norm.contains("don chua xu ly") || norm.contains("don dang dong goi")
				|| norm.contains("da tieu") || norm.contains("chi tieu") || norm.contains("tieu bao nhieu")
				|| norm.contains("tong so tien") || norm.contains("tong tien") || norm.contains("da mua hang")
				|| norm.contains("doanh thu") || norm.contains("doanh so")
				|| norm.contains("ton kho") || norm.contains("bien dong kho") || norm.contains("lich su kho")
				|| norm.contains("sap qua han") || norm.contains("da luu bao nhieu dia chi")
				|| norm.contains("da luu may dia chi") || norm.contains("du dieu kien dat hang")
				|| norm.contains("tai khoan toi") || norm.contains("ho so cua toi")
				|| norm.contains("quyet toan don") || norm.contains("tim shop")
				|| norm.contains("bien lai rut tien") || norm.contains("ly do bi go")
				|| norm.contains("don nay co huy") || norm.contains("don nay co danh gia")
				|| norm.contains("phien thanh toan bi dong")
				|| norm.contains("thang nay") || norm.contains("thang qua") || norm.contains("tuan nay")
				|| norm.contains("trong gio") || norm.contains("tien ve vi") || norm.contains("don bi huy")
				|| norm.contains("chua thanh toan") || norm.contains("tien hoan ve chua")
				|| norm.contains("thong bao chua doc") || norm.contains("co thong bao")
				|| norm.contains("thong bao moi") || norm.contains("phien thanh toan hien tai")
				|| norm.contains("cho thanh toan hien tai")) {
			return Optional.empty();
		}

		Tier1Rule matched = null;
		String matchedPattern = "";
		for (Tier1Rule rule : loader.tier1Rules()) {
			if (!allowedAudiences.contains(rule.audience())) {
				continue;
			}
			for (String rawPattern : rule.patterns()) {
				String normPattern = VietnameseText.normalize(rawPattern);
				if (!normPattern.isEmpty() && norm.contains(normPattern)) {
					if (matched != null && !matched.id().equals(rule.id())) {
						// If one pattern strictly specializes the other (e.g. "huy don hang" vs "huy don hang co mat phi"), keep the more specific rule.
						if (normPattern.contains(matchedPattern)) {
							matched = rule;
							matchedPattern = normPattern;
							break;
						}
						if (matchedPattern.contains(normPattern)) {
							break;
						}
						// Compound multi-topic policy question (e.g. "COD hay voucher?"): defer to Tier 3 so all topics are answered.
						return Optional.empty();
					}
					if (normPattern.length() > matchedPattern.length()) {
						matched = rule;
						matchedPattern = normPattern;
					}
					break;
				}
			}
		}
		if (matched != null) {
			return Optional.of(new MatchResult(
					matched.answer(),
					new PolicyCitation(matched.policyId(), matched.title(), matched.url())));
		}
		return Optional.empty();
	}

	private static boolean containsPriceOrProductCue(String norm) {
		return norm.matches(".*\\b(tim|mua(?!\\s+(?:ngay|ban|vua\\s+ban))|laptop|dien thoai|tai nghe|chuot|ban phim|duoi\\s+\\d|tren\\s+\\d|so sanh|nen chon|tu van|goi y|cua toi|cai thu|thu nhat|thu hai|thu ba|con hang|het hang|sap het hang|san pham nay|mau nay|mau vua)\\b.*");
	}

	public record MatchResult(String answer, PolicyCitation citation) {}
}
