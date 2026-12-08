package com.example.product_service.ai.client;

import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.dto.CategoryOption;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Gemini API REST v1beta adapter using {@code gemini-embedding-001} and {@code gemini-3.5-flash-lite}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "product.ai", name = "enabled", havingValue = "true")
public class GeminiAiProviderClient implements AiProviderClient {

    private static final String API_KEY_HEADER = "x-goog-api-key";

    private final RestClient aiRestClient;
    private final AiProperties properties;
    private final ObjectMapper objectMapper;

    @Override
    public boolean isAvailable() {
        return properties.isEnabled()
                && properties.getApiKey() != null
                && !properties.getApiKey().isBlank();
    }

    @Override
    public float[] embedText(String text, EmbeddingTaskType taskType) {
        ensureConfigured();
        Map<String, Object> body = Map.of(
                "content", Map.of("parts", List.of(Map.of("text", text))),
                "taskType", taskType.name(),
                "outputDimensionality", properties.getEmbeddingDimensions()
        );
        String uri = "/v1beta/models/{model}:embedContent";
        try {
            String raw = aiRestClient.post()
                    .uri(uri, properties.getEmbeddingModel())
                    .header(API_KEY_HEADER, properties.getApiKey().trim())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            return extractAndNormalizeEmbedding(raw);
        } catch (RestClientResponseException e) {
            boolean rateLimited = e.getStatusCode().value() == 429;
            throw new AiProviderException("Gemini embedContent failed: HTTP " + e.getStatusCode().value(), rateLimited, e);
        } catch (RestClientException e) {
            throw new AiProviderException("Gemini embedContent request failed", false, e);
        }
    }

    @Override
    public ParsedSearchIntent parseSearchIntent(String query, List<CategoryOption> categories) {
        ensureConfigured();
        String prompt = buildIntentPrompt(query, categories);
        Map<String, Object> generationConfig = new HashMap<>();
        generationConfig.put("responseMimeType", "application/json");
        generationConfig.put("temperature", 0.0);

        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt)))),
                "generationConfig", generationConfig
        );
        String uri = "/v1beta/models/{model}:generateContent";
        try {
            String raw = aiRestClient.post()
                    .uri(uri, properties.getChatModel())
                    .header(API_KEY_HEADER, properties.getApiKey().trim())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            String modelText = extractCandidateText(raw);
            Set<UUID> validCategoryIds = categories.stream()
                    .map(CategoryOption::categoryId)
                    .collect(Collectors.toSet());
            return parseIntentJson(modelText, query, validCategoryIds);
        } catch (RestClientResponseException e) {
            boolean rateLimited = e.getStatusCode().value() == 429;
            throw new AiProviderException("Gemini generateContent failed: HTTP " + e.getStatusCode().value(), rateLimited, e);
        } catch (RestClientException e) {
            throw new AiProviderException("Gemini generateContent request failed", false, e);
        }
    }

    float[] extractAndNormalizeEmbedding(String rawResponse) {
        try {
            JsonNode root = objectMapper.readTree(rawResponse);
            JsonNode valuesNode = root.path("embedding").path("values");
            if (!valuesNode.isArray() || valuesNode.isEmpty()) {
                throw new AiProviderException("Gemini embedding response missing values", false);
            }
            float[] vector = new float[valuesNode.size()];
            double normSq = 0.0d;
            for (int i = 0; i < valuesNode.size(); i++) {
                float v = (float) valuesNode.get(i).asDouble();
                vector[i] = v;
                normSq += (double) v * v;
            }
            if (normSq > 0.0d) {
                double norm = Math.sqrt(normSq);
                for (int i = 0; i < vector.length; i++) {
                    vector[i] = (float) (vector[i] / norm);
                }
            }
            return vector;
        } catch (AiProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new AiProviderException("Failed to parse Gemini embedding response", false, e);
        }
    }

    String extractCandidateText(String rawResponse) {
        try {
            JsonNode root = objectMapper.readTree(rawResponse);
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                throw new AiProviderException("Gemini response missing candidate parts", false);
            }
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : parts) {
                if (part.path("thought").asBoolean(false)) {
                    continue;
                }
                if (part.hasNonNull("text")) {
                    sb.append(part.get("text").asText());
                }
            }
            String text = sb.toString().trim();
            if (text.isEmpty()) {
                throw new AiProviderException("Gemini response contained empty text", false);
            }
            return text;
        } catch (AiProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new AiProviderException("Failed to parse Gemini generateContent envelope", false, e);
        }
    }

    ParsedSearchIntent parseIntentJson(String rawText, String fallbackQuery, Set<UUID> validCategoryIds) {
        String cleaned = stripMarkdownCodeFence(rawText);
        try {
            JsonNode node = objectMapper.readTree(cleaned);
            String semanticQuery = node.path("semanticQuery").asText("").trim();
            if (semanticQuery.isEmpty()) {
                semanticQuery = fallbackQuery;
            }

            UUID categoryId = null;
            if (node.hasNonNull("categoryId")) {
                String rawCat = node.get("categoryId").asText("").trim();
                if (!rawCat.isEmpty() && !"null".equalsIgnoreCase(rawCat)) {
                    try {
                        UUID parsedCat = UUID.fromString(rawCat);
                        if (validCategoryIds.contains(parsedCat)) {
                            categoryId = parsedCat;
                        }
                    } catch (IllegalArgumentException ignored) {
                        log.debug("Ignoring invalid categoryId from Gemini output: {}", rawCat);
                    }
                }
            }

            Long minPrice = parsePositivePrice(node.get("minPriceVnd"));
            Long maxPrice = parsePositivePrice(node.get("maxPriceVnd"));
            if (minPrice != null && maxPrice != null && minPrice > maxPrice) {
                // Drop conflicting bounds rather than failing user search.
                minPrice = null;
                maxPrice = null;
            }

            return new ParsedSearchIntent(semanticQuery, categoryId, minPrice, maxPrice);
        } catch (Exception e) {
            throw new AiProviderException("Failed to parse Gemini intent JSON", false, e);
        }
    }

    private String buildIntentPrompt(String query, List<CategoryOption> categories) {
        String categoryLines = categories.stream()
                .map(c -> "- " + c.categoryId() + ": " + c.categoryName())
                .collect(Collectors.joining("\n"));
        return """
                Phân tích truy vấn tìm kiếm sản phẩm tiếng Việt sau và trả về đúng 1 JSON object với 4 khóa:
                - "semanticQuery": chuỗi mô tả sản phẩm cốt lõi (bỏ phần ràng buộc giá nếu có), không rỗng.
                - "categoryId": UUID đúng từ danh sách ngành hàng dưới đây CHỈ KHI chắc chắn rõ ngành hàng, nếu mơ hồ hoặc liên quan nhiều ngành thì trả null.
                - "minPriceVnd": số nguyên VND >= 0 nếu có giá tối thiểu (ví dụ "trên 500k" -> 500000), ngược lại null.
                - "maxPriceVnd": số nguyên VND >= 0 nếu có giá tối đa (ví dụ "dưới 1 triệu" -> 1000000), ngược lại null.

                Danh sách ngành hàng hợp lệ:
                %s

                Truy vấn người dùng:
                <<<%s>>>
                """.formatted(categoryLines, query);
    }

    private Long parsePositivePrice(JsonNode node) {
        if (node == null || node.isNull() || !node.isNumber()) {
            return null;
        }
        long value = node.asLong(-1L);
        return value >= 0 ? value : null;
    }

    private String stripMarkdownCodeFence(String text) {
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline >= 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }

    private void ensureConfigured() {
        if (!isAvailable()) {
            throw new AiProviderException("Gemini API key is not configured", false);
        }
    }
}
