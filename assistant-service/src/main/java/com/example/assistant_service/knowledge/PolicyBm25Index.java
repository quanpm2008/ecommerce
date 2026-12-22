package com.example.assistant_service.knowledge;

import com.example.assistant_service.knowledge.KnowledgeLoader.PolicyChunk;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * In-memory BM25 index over policy and FAQ Markdown chunks.
 * Enforces hard audience pre-filtering BEFORE scoring so restricted chunks never enter model context.
 */
@Component
public class PolicyBm25Index {

	private static final double K1 = 1.2;
	private static final double B = 0.75;
	private static final double CANONICAL_BOOST = 2.0;
	public static final double DEFAULT_PREFETCH_MIN_SCORE = 3.5;
	public static final double DEFAULT_TOOL_MIN_SCORE = 1.5;

	private static final Set<String> QUERY_STOPWORDS = Set.of(
			"la", "va", "cua", "co", "khong", "duoc", "cho", "toi", "minh", "ban", "em", "anh", "chi",
			"nay", "kia", "do", "cac", "nhung", "mot", "nhieu", "rat", "da", "dang", "se", "thi", "ma",
			"o", "tai", "tu", "den", "voi", "ve", "trong", "ngoai", "tren", "duoi", "nao", "gi", "sao",
			"the", "hay", "hoac", "nhu", "bi", "nen", "can", "muon", "xin", "oi", "a", "nha", "nhe",
			"de", "khi", "neu", "vi", "boi", "hom", "qua", "mai", "vua", "roi", "chua", "phai", "bao");

	private final List<IndexedChunk> documents;
	private final Map<String, Integer> docFrequencies;
	private final double avgDocLength;
	private final Map<String, List<String>> normalizedSynonyms;

	public PolicyBm25Index(KnowledgeLoader loader) {
		List<IndexedChunk> indexed = new ArrayList<>();
		Map<String, Integer> df = new HashMap<>();
		long totalLength = 0;

		for (PolicyChunk chunk : loader.chunks()) {
			Map<String, Integer> tf = new HashMap<>();
			int length = 0;
			length += addWeightedTerms(tf, VietnameseText.tokenizeUnigramsAndBigrams(chunk.sectionTitle()), 2);
			length += addWeightedTerms(tf, VietnameseText.tokenizeUnigramsAndBigrams(chunk.docTitle()), 1);
			length += addWeightedTerms(tf, VietnameseText.tokenizeUnigramsAndBigrams(chunk.body()), 1);

			for (String term : tf.keySet()) {
				df.merge(term, 1, Integer::sum);
			}
			totalLength += length;
			indexed.add(new IndexedChunk(chunk, tf, length));
		}

		this.documents = List.copyOf(indexed);
		this.docFrequencies = Map.copyOf(df);
		this.avgDocLength = indexed.isEmpty() ? 1.0 : (double) totalLength / indexed.size();

		Map<String, List<String>> syn = new LinkedHashMap<>();
		loader.synonyms().forEach((k, vals) -> {
			String normKey = VietnameseText.normalize(k);
			List<String> normVals = vals.stream().map(VietnameseText::normalize).filter(v -> !v.isEmpty()).toList();
			if (!normKey.isEmpty() && !normVals.isEmpty()) {
				syn.put(normKey, normVals);
			}
		});
		this.normalizedSynonyms = Map.copyOf(syn);
	}

	public List<ScoredChunk> search(String query, Set<String> allowedAudiences, int topK) {
		return search(query, allowedAudiences, topK, DEFAULT_TOOL_MIN_SCORE);
	}

	public List<ScoredChunk> search(String query, Set<String> allowedAudiences, int topK, double minScore) {
		if (query == null || query.isBlank() || documents.isEmpty() || allowedAudiences == null || allowedAudiences.isEmpty()) {
			return List.of();
		}
		Map<String, Double> queryWeights = buildExpandedQuery(query);
		if (queryWeights.isEmpty()) {
			return List.of();
		}
		int originalUnigrams = countInformativeUnigrams(query);
		boolean strictPrefetch = minScore >= DEFAULT_PREFETCH_MIN_SCORE;

		int totalDocs = documents.size();
		List<ScoredChunk> hits = new ArrayList<>();
		for (IndexedChunk doc : documents) {
			if (!allowedAudiences.contains(doc.chunk().audience())) {
				continue;
			}
			double score = 0.0;
			int matchedTerms = 0;
			int matchedBigrams = 0;
			for (Map.Entry<String, Double> qTerm : queryWeights.entrySet()) {
				Integer rawTf = doc.termFreq().get(qTerm.getKey());
				if (rawTf == null || rawTf <= 0) {
					continue;
				}
				int df = docFrequencies.getOrDefault(qTerm.getKey(), 0);
				double idf = Math.log(1.0 + (totalDocs - df + 0.5) / (df + 0.5));
				double tf = rawTf.doubleValue();
				double norm = tf * (K1 + 1.0) / (tf + K1 * (1.0 - B + B * (doc.length() / avgDocLength)));
				score += qTerm.getValue() * idf * norm;
				matchedTerms++;
				if (isContentBigram(qTerm.getKey())) {
					matchedBigrams++;
				}
			}
			if (score > 0.0 && matchedTerms > 0) {
				if (strictPrefetch && !meetsPrefetchRelevance(originalUnigrams, matchedTerms, matchedBigrams)) {
					continue;
				}
				if (doc.chunk().isCanonical()) {
					score *= CANONICAL_BOOST;
				}
				if (score >= minScore) {
					hits.add(new ScoredChunk(doc.chunk(), score));
				}
			}
		}

		hits.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
		return hits.size() <= topK ? hits : hits.subList(0, topK);
	}

	private static boolean meetsPrefetchRelevance(int originalUnigrams, int matchedTerms, int matchedContentBigrams) {
		if (matchedContentBigrams >= 1) {
			return true;
		}
		return originalUnigrams <= 1 && matchedTerms >= 1;
	}

	private static boolean isContentBigram(String token) {
		int sep = token.indexOf('_');
		if (sep <= 0 || sep >= token.length() - 1) {
			return false;
		}
		String left = token.substring(0, sep);
		String right = token.substring(sep + 1);
		return !QUERY_STOPWORDS.contains(left) && !QUERY_STOPWORDS.contains(right);
	}

	private static int countInformativeUnigrams(String query) {
		int count = 0;
		for (String word : VietnameseText.words(query)) {
			if (!QUERY_STOPWORDS.contains(word)) {
				count++;
			}
		}
		return count;
	}

	private Map<String, Double> buildExpandedQuery(String query) {
		Map<String, Double> weights = new LinkedHashMap<>();
		for (String token : VietnameseText.tokenizeUnigramsAndBigrams(query)) {
			if (isInformativeQueryToken(token)) {
				weights.merge(token, 1.0, Math::max);
			}
		}
		String normalizedQuery = VietnameseText.normalize(query);
		for (Map.Entry<String, List<String>> entry : normalizedSynonyms.entrySet()) {
			if (normalizedQuery.contains(entry.getKey())) {
				for (String alias : entry.getValue()) {
					for (String token : VietnameseText.tokenizeUnigramsAndBigrams(alias)) {
						if (isInformativeQueryToken(token)) {
							weights.putIfAbsent(token, 0.45);
						}
					}
				}
			}
		}
		return weights;
	}

	private static boolean isInformativeQueryToken(String token) {
		if (token == null || token.isBlank()) {
			return false;
		}
		int sep = token.indexOf('_');
		if (sep < 0) {
			return !QUERY_STOPWORDS.contains(token);
		}
		String left = token.substring(0, sep);
		String right = token.substring(sep + 1);
		return !(QUERY_STOPWORDS.contains(left) && QUERY_STOPWORDS.contains(right));
	}

	private static int addWeightedTerms(Map<String, Integer> tf, List<String> tokens, int weight) {
		for (String token : tokens) {
			tf.merge(token, weight, Integer::sum);
		}
		return tokens.size() * weight;
	}

	private record IndexedChunk(PolicyChunk chunk, Map<String, Integer> termFreq, int length) {}

	public record ScoredChunk(PolicyChunk chunk, double score) {}
}
