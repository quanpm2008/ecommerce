package com.example.assistant_service.knowledge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class VietnameseText {

	private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
	private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
	private static final Pattern EMAIL_PATTERN = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
	private static final Pattern VN_PHONE_PATTERN = Pattern.compile("(?:\\+?84|0)(?:[\\s.\\-]?\\d){8,10}\\b");

	private VietnameseText() {}

	/** Normalizes Vietnamese text matching P-37: strip diacritics, map đ/Đ -> d, lowercase. */
	public static String normalize(String input) {
		if (input == null || input.isBlank()) {
			return "";
		}
		String replaced = input.replace('đ', 'd').replace('Đ', 'd');
		String decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD);
		String ascii = COMBINING_MARKS.matcher(decomposed).replaceAll("").toLowerCase(Locale.ROOT);
		return ascii.replaceAll("\\s+", " ").trim();
	}

	public static List<String> words(String input) {
		String normalized = normalize(input);
		if (normalized.isEmpty()) {
			return List.of();
		}
		String[] raw = NON_ALNUM.split(normalized);
		List<String> out = new ArrayList<>(raw.length);
		for (String token : raw) {
			if (!token.isEmpty()) {
				out.add(token);
			}
		}
		return out;
	}

	public static List<String> tokenizeUnigramsAndBigrams(String input) {
		List<String> words = words(input);
		if (words.isEmpty()) {
			return List.of();
		}
		List<String> tokens = new ArrayList<>(words.size() * 2);
		tokens.addAll(words);
		for (int i = 0; i < words.size() - 1; i++) {
			tokens.add(words.get(i) + "_" + words.get(i + 1));
		}
		return tokens;
	}

	public static String redactPii(String input) {
		if (input == null || input.isEmpty()) {
			return input;
		}
		String noEmail = EMAIL_PATTERN.matcher(input).replaceAll("[EMAIL_REDACTED]");
		return VN_PHONE_PATTERN.matcher(noEmail).replaceAll("[PHONE_REDACTED]");
	}
}
