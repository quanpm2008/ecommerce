package com.example.assistant_service.service;

import com.example.assistant_service.client.ProductCatalogClient.CategorySummary;
import com.example.assistant_service.knowledge.VietnameseText;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Tier 2 rule-based parser for Vietnamese product search queries (P-37 accentless normalization).
 * Extracts hard price bounds, sort preference, category hint, and clean search keywords.
 * Also supplies hard price constraints and pre-fetch hints for Tier 3.
 */
@Component
public class Tier2RuleParser {

	private static final Pattern RANGE_PRICE = Pattern.compile(
			"\\btu\\s+(\\d+(?:[.,]\\d+)?)\\s*(trieu|tr|nghin|ngan|k|d|vnd)?(?:\\s*(\\d+))?\\s+(?:den|toi)\\s+(\\d+(?:[.,]\\d+)?)\\s*(trieu|tr|nghin|ngan|k|d|vnd)?(?:\\s*(\\d+))?\\b");
	private static final Pattern MAX_PRICE = Pattern.compile(
			"\\b(?:duoi|toi da|khong qua|nho hon|<=?)\\s+(\\d+(?:[.,]\\d+)?)\\s*(trieu|tr|nghin|ngan|k|d|vnd)?(?:\\s*(\\d+))?\\b");
	private static final Pattern MIN_PRICE = Pattern.compile(
			"\\b(?:tren|tu|toi thieu|lon hon|>=?)\\s+(\\d+(?:[.,]\\d+)?)\\s*(trieu|tr|nghin|ngan|k|d|vnd)?(?:\\s*(\\d+))?\\b");
	private static final Pattern COMPACT_PRICE = Pattern.compile(
			"\\b(\\d+)\\s*(tr|trieu|k)\\s*(\\d+)?\\b");
	private static final Pattern SOFT_PRICE = Pattern.compile(
			"\\b(?:tam|khoang|xap xi)\\s+\\d+(?:[.,]\\d+)?\\s*(?:trieu|tr|nghin|ngan|k|d|vnd)?(?:\\s*\\d+)?\\b");

	private static final Pattern REASONING_CUES = Pattern.compile(
			"\\b(?:so sanh|nen chon|phu hop|tu van|goi y|tai sao|vi sao|pin trau|sinh vien|van phong|hieu nang|choi game|cai thu|mau vua|mau nay|do gi|mon gi|mon nao|gi cho)\\b|\\b(?:tam|khoang|xap xi)\\s+\\d|\\b\\d+\\s*tuoi\\b|\\bhoac\\b|\\bhay\\s+(?!(?:khong|chua|nhat|dung|bi|xem|hoi|tim|nhieu)\\b)[a-z0-9]+\\s+[a-z0-9]+");

	private static final Pattern POLICY_CUES = Pattern.compile(
			"\\b(huy don|hoan tien|doi tra|tra hang|thanh toan|hoa hong|rut tien|rut duoc|quyet toan|quy trinh|vi pham|khoi phuc|admin|dia chi|mat khau|tai khoan|tach don|bi khoa|banned|con hang|sap het hang|7 ngay|15 phut|chinh sach|bao hanh|nguoi ban|mua ngay)\\b");

	private static final Pattern SHOPPING_KEYWORDS = Pattern.compile(
			"\\b(tim|mua|laptop|may tinh|dien thoai|tai nghe|chuot|ban phim|man hinh|sac|op lung|ao|quan|vay|giay|tui xach|noi chien|noi com|chao|sua rua mat|kem chong nang|kem duong|duong da|my pham|skincare|sach|but|xe day|cho be|binh sua|sua bot|leu|ta tay|banh quy|gia re|ban chay(?: nhat)?|moi nhat|danh gia (?:cao|tot)(?: nhat)?|rating cao|nhieu sao|sao cao|top\\s+\\d+)\\b");

	private static final Map<String, List<String>> CATEGORY_HINTS = Map.ofEntries(
			Map.entry("thoi trang", List.of("ao khoac", "ao phong", "ao so mi", "quan ao", "quan ", "vay", "giay", "tui xach", "ao")),
			Map.entry("dien thoai & phu kien", List.of("dien thoai", "iphone", "samsung", "xiaomi", "op lung", "sac du phong", "cu sac")),
			Map.entry("may tinh & thiet bi dien tu", List.of("laptop", "may tinh", "chuot", "ban phim", "tai nghe", "man hinh")),
			Map.entry("nha cua & doi song", List.of("noi chien", "noi com", "chao chong dinh", "gia dung", "noi that", "nha bep")),
			Map.entry("sac dep & cham soc ca nhan", List.of("kem chong nang", "sua rua mat", "kem duong", "duong da", "my pham", "skincare", "serum", "tay trang", "mat na", "dau goi", "sua tam")),
			Map.entry("suc khoe", List.of("huyet ap", "suc khoe", "y te")),
			Map.entry("me & be", List.of("xe day", "em be", "cho be", "tre em", "so sinh", "me va be", "do choi", "binh sua", "sua bot", "khan sua", "ghe an dam", "ta dan")),
			Map.entry("thuc pham & do uong", List.of("banh quy", "do an", "banh keo", "do uong")),
			Map.entry("sach & van phong pham", List.of("sach", "but", "vo ", "van phong pham")),
			Map.entry("the thao & ngoai troi", List.of("leu", "cam trai", "ta tay", "tap gym", "the thao", "chay bo"))
	);

	public ParsedQuery parse(String message, List<CategorySummary> categories) {
		String norm = VietnameseText.normalize(message);
		if (norm.isEmpty()) {
			return new ParsedQuery("", null, null, null, null, "createdAt,desc", false, false);
		}

		Long minPrice = null;
		Long maxPrice = null;
		boolean isSoftPrice = SOFT_PRICE.matcher(norm).find();
		String working = norm;

		Matcher range = RANGE_PRICE.matcher(working);
		if (range.find()) {
			String unit1 = range.group(2) != null ? range.group(2) : range.group(5);
			String unit2 = range.group(5) != null ? range.group(5) : range.group(2);
			minPrice = toVnd(range.group(1), unit1, range.group(3));
			maxPrice = toVnd(range.group(4), unit2, range.group(6));
			working = working.replace(range.group(0), " ");
		}
		else if (!isSoftPrice) {
			Matcher maxM = MAX_PRICE.matcher(working);
			if (maxM.find()) {
				maxPrice = toVnd(maxM.group(1), maxM.group(2), maxM.group(3));
				working = working.replace(maxM.group(0), " ");
			}
			Matcher minM = MIN_PRICE.matcher(working);
			if (minM.find()) {
				minPrice = toVnd(minM.group(1), minM.group(2), minM.group(3));
				working = working.replace(minM.group(0), " ");
			}
			if (maxPrice == null && minPrice == null) {
				Matcher compact = COMPACT_PRICE.matcher(working);
				if (compact.find()) {
					maxPrice = toVnd(compact.group(1), compact.group(2), compact.group(3));
					working = working.replace(compact.group(0), " ");
				}
			}
		}
		else {
			working = SOFT_PRICE.matcher(working).replaceAll(" ");
		}

		String sort = "createdAt,desc";
		if (norm.contains("danh gia cao") || norm.contains("danh gia tot")
				|| norm.contains("rating cao") || norm.contains("nhieu sao") || norm.contains("sao cao")) {
			sort = "ratingAverage,desc";
		}
		else if (norm.contains("gia re") || norm.contains("re nhat") || norm.contains("gia thap")) {
			sort = "priceVnd,asc";
		}
		else if (norm.contains("gia cao") || norm.contains("dat nhat")) {
			sort = "priceVnd,desc";
		}

		CategorySummary matchedCat = matchCategory(norm, categories);
		String cleanQuery = stripGenericCategoryLabel(cleanKeywords(working), matchedCat);

		boolean hasReasoning = REASONING_CUES.matcher(norm).find() || POLICY_CUES.matcher(norm).find();
		boolean hasPrice = minPrice != null || maxPrice != null;
		boolean hasShopping = SHOPPING_KEYWORDS.matcher(norm).find() || hasPrice || matchedCat != null;

		return new ParsedQuery(
				cleanQuery,
				matchedCat == null ? null : matchedCat.categoryId(),
				matchedCat == null ? null : matchedCat.categoryName(),
				minPrice,
				maxPrice,
				sort,
				hasReasoning || !hasShopping,
				hasShopping);
	}

	private static CategorySummary matchCategory(String norm, List<CategorySummary> categories) {
		if (categories == null || categories.isEmpty()) {
			return null;
		}
		for (CategorySummary cat : categories) {
			String normCat = VietnameseText.normalize(cat.categoryName());
			if (!normCat.isEmpty() && norm.contains(normCat)) {
				return cat;
			}
		}
		for (Map.Entry<String, List<String>> entry : CATEGORY_HINTS.entrySet()) {
			for (String hint : entry.getValue()) {
				String trimmedHint = hint.trim();
				if (Pattern.compile("\\b" + Pattern.quote(trimmedHint) + "\\b").matcher(norm).find()) {
					for (CategorySummary cat : categories) {
						String normCat = VietnameseText.normalize(cat.categoryName());
						if (normCat.contains(entry.getKey())) {
							return cat;
						}
					}
				}
			}
		}
		return null;
	}

	private static final Pattern BRAND_OR_SPEC_TOKEN = Pattern.compile(
			"\\b(dell|asus|macbook|iphone|samsung|xiaomi|sony|logitech|keychron|anker|anessa|cerave|parker|bluetooth|co day|khong day|chong nuoc|chong soc)\\b");

	private static final List<String> CORE_PRODUCT_NOUNS = List.of(
			"pin du phong", "binh giu nhiet", "kem chong nang", "sua rua mat", "bop viet",
			"ban phim", "tai nghe", "man hinh", "dien thoai", "may tinh", "o cung",
			"cu sac", "cap sac", "op lung", "gia do", "ao khoac", "ao thun", "ao so mi",
			"ao polo", "quan jeans", "quan short", "tui tote", "tui xach", "giay sneaker",
			"noi chien", "noi com", "may xay", "den ban", "ke sach", "ga goi", "khan mat",
			"nhiet ke", "so tay", "binh hoa", "am tra", "chen tra", "de nang",
			"laptop", "chuot", "webcam", "loa", "hub", "ssd", "chao", "noi",
			"sach", "ao", "quan", "giay", "tui", "mu", "vay", "serum");

	private static String cleanKeywords(String working) {
		String cleaned = working
				.replaceAll("\\btop\\s+\\d+\\b", " ")
				.replaceAll("^(?:(?:cho\\s+toi|cho\\s+minh|cho\\s+em|cho\\s+hoi|tim\\s+kiem|tim|goi\\s+y|xem|hien\\s+thi|lay)\\s+)?\\d{1,2}\\s+(?=(?:san\\s+pham|sp|mon|mau|cai|chiec|loai|shop|cua\\s+hang|laptop|dien\\s+thoai|tai\\s+nghe|chuot|ban\\s+phim|man\\s+hinh|ao|quan|vay|giay|tui|sach)\\b)", " ")
				.replaceAll("\\b(?:cho\\s+)?(?:dan\\s+)?(?:de\\s+)?(?:(?:viet|hoc|lam)\\s+)?code(?:\\s+(?:java|python|web|js|c))?\\b", " ")
				.replaceAll("\\b(?:cho\\s+)?dan\\s+lap\\s+trinh\\b", " ")
				.replaceAll("\\b(?:hoc\\s+)?lap\\s+trinh\\b", " ")
				.replaceAll("\\b(?:tim\\s+kiem|tim|mua|muon|can|co\\s+ban|hien\\s+thi|gioi\\s+thieu|tu\\s+van|goi\\s+y|kiem\\s+tra)\\b", " ")
				.replaceAll("\\b(?:giup\\s+toi|giup\\s+minh|giup\\s+em|cho\\s+toi|cho\\s+minh|cho\\s+em(?!\\s+be\\b)|cho\\s+hoi|giup)\\b", " ")
				.replaceAll("\\bhien\\s+(?:tai|co|dang|nay|con)\\b", " ")
				.replaceAll("\\bdang\\s+(?=(?:duoc|co|ban|mo\\s+ban|chay|hot|danh\\s+gia|giam|top|noi|ua\\s+chuong)\\b)", " ")
				.replaceAll("\\b(?:bay\\s+gio|luc\\s+nay|hom\\s+nay|tren\\s+san|cua\\s+san|o\\s+day)\\b", " ")
				.replaceAll("\\b(?:nhung|cac)\\s+(?=(?:san\\s+pham|sp|mon|mau|loai|cai|gi|nao|shop|cua\\s+hang|laptop|dien\\s+thoai|tai\\s+nghe|chuot|ban\\s+phim|man\\s+hinh|ao|quan|vay|giay|tui|sach|do)\\b)", " ")
				.replaceAll("\\b(?:la\\s+nhung\\s+gi|gom\\s+nhung\\s+gi|co\\s+nhung\\s+gi|la\\s+gi|gom\\s+gi|nhung\\s+gi|co\\s+gi|cai\\s+gi|mon\\s+gi)\\b", " ")
				.replaceAll("\\b(?:san\\s+pham|sp|loai\\s+nao|mau\\s+nao|cai\\s+nao|mon\\s+nao|bao\\s+nhieu|nhu\\s+the\\s+nao|ra\\s+sao|duoc\\s+khong|khong\\s+a|khong\\s+nhe)\\b", " ")
				.replaceAll("\\b(?:(?:co\\s+)?danh\\s+gia\\s+(?:cao|tot)(?:\\s+nhat)?|(?:co\\s+)?rating\\s+cao(?:\\s+nhat)?|(?:co\\s+)?nhieu\\s+sao(?:\\s+nhat)?|sao\\s+cao(?:\\s+nhat)?)\\b", " ")
				.replaceAll("\\b(?:ban\\s+chay\\s+nhat|ban\\s+chay|moi\\s+nhat|gia\\s+re|re\\s+nhat|gia\\s+thap(?:\\s+nhat)?|gia\\s+cao(?:\\s+nhat)?|dat\\s+nhat|gia\\s+tot|gia\\s+mem|chat\\s+luong|tot\\s+nhat|ua\\s+chuong(?:\\s+nhat)?|pho\\s+bien(?:\\s+nhat)?|gia)\\b", " ")
				.replaceAll("\\b(?:shop\\s+oi|oi\\s+shop|chao\\s+shop|cam\\s+on\\s+shop|ad\\s+oi)\\b", " ")
				.replaceAll("^(?:shop|ad)\\s+(?=(?:co\\s+ban|tim|cho|gui|xem|giup|tu\\s+van)\\b)|\\b(?:nhe|nha|voi|a)\\s+(?:shop|ad)\\s*$", " ")
				.replaceAll("\\b(?:toi|minh|oi|nhe|nha|nao|duoc|hay)\\b", " ")
				.replaceAll("\\bkhong\\s*$", " ")
				.replaceAll("^\\s*(?:co|xem|xin)\\s+|\\s+(?:co|a)\\s*$", " ")
				.replaceAll("[^a-z0-9\\s]", " ")
				.replaceAll("\\s+", " ")
				.trim();
		return cleaned;
	}

	/**
	 * True when user asked solely for global "bán chạy" ranking without any product keyword,
	 * because the public catalog API does not expose sales-count sorting yet.
	 */
	public static boolean isBestsellerOnlyRequest(String message, ParsedQuery parsed) {
		if (parsed == null || (parsed.query() != null && !parsed.query().isBlank())) {
			return false;
		}
		String norm = VietnameseText.normalize(message);
		return norm.contains("ban chay");
	}

	/**
	 * True when user specifically asked to search or rank shops/stores (without a product keyword).
	 */
	public static boolean isShopOnlyRequest(ParsedQuery parsed) {
		if (parsed == null || parsed.categoryId() != null || parsed.query() == null) {
			return false;
		}
		String q = parsed.query().trim();
		return q.equals("shop") || q.equals("cua hang");
	}

	/**
	 * Produces a safe fallback keyword when strict OpenSearch Operator.AND fails due to extra descriptive modifiers,
	 * preserving explicit brands and strict technical specs (e.g. bluetooth, wired vs wireless).
	 */
	public static String relaxQuery(String query) {
		String norm = VietnameseText.normalize(query);
		if (norm.isEmpty()) {
			return null;
		}
		if (norm.contains("sac du phong")) {
			return "pin du phong";
		}
		if (norm.contains("duong da") || norm.contains("cham soc da")) {
			return "duong";
		}
		if (norm.equals("but viet") || norm.equals("but muc") || norm.equals("but chi") || norm.equals("but bi")) {
			return "but";
		}
		if (BRAND_OR_SPEC_TOKEN.matcher(norm).find()) {
			return null;
		}
		for (String noun : CORE_PRODUCT_NOUNS) {
			if (Pattern.compile("\\b" + Pattern.quote(noun) + "\\b").matcher(norm).find() && !norm.equals(noun)) {
				return noun;
			}
		}
		return null;
	}

	private static String stripGenericCategoryLabel(String query, CategorySummary matchedCat) {
		if (matchedCat == null || query == null || query.isBlank()) {
			return query;
		}
		String stripped = query.replaceFirst("^(?:my pham|van phong pham|do gia dung|do the thao|me va be)(?:\\s+|$)", "").trim();
		if (stripped.equals("skincare") || stripped.equals("do skincare")) {
			return "";
		}
		return stripped;
	}

	private static Long toVnd(String numRaw, String unitRaw, String fractionalTail) {
		if (numRaw == null) {
			return null;
		}
		double base = Double.parseDouble(numRaw.replace(',', '.'));
		String unit = unitRaw == null ? "" : unitRaw;
		long multiplier = switch (unit) {
			case "tr", "trieu" -> 1_000_000L;
			case "k", "nghin", "ngan" -> 1_000L;
			case "d", "vnd" -> 1L;
			default -> base >= 1000 ? 1L : 1_000_000L;
		};
		long total = Math.round(base * multiplier);
		if (fractionalTail != null && !fractionalTail.isBlank() && multiplier >= 1_000L) {
			long tail = Long.parseLong(fractionalTail);
			long tailMultiplier = multiplier / (long) Math.pow(10, fractionalTail.length());
			if (tailMultiplier > 0) {
				total += tail * tailMultiplier;
			}
		}
		return total;
	}

	public record ParsedQuery(
			String query,
			UUID categoryId,
			String categoryName,
			Long minPriceVnd,
			Long maxPriceVnd,
			String sort,
			boolean requiresTier3,
			boolean hasShoppingIntent) {}
}
