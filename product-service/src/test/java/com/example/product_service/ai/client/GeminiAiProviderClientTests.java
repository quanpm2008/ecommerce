package com.example.product_service.ai.client;

import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GeminiAiProviderClientTests {

    private GeminiAiProviderClient client;

    @BeforeEach
    void setUp() {
        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setApiKey("test-key");
        client = new GeminiAiProviderClient(RestClient.create(), props, new ObjectMapper());
    }

    @Test
    void extractAndNormalizeEmbeddingReturnsUnitVector() {
        String raw = """
                {
                  "embedding": {
                    "values": [3.0, 4.0]
                  }
                }
                """;

        float[] vector = client.extractAndNormalizeEmbedding(raw);
        assertEquals(2, vector.length);
        assertEquals(0.6f, vector[0], 1e-5f);
        assertEquals(0.8f, vector[1], 1e-5f);
    }

    @Test
    void parseIntentJsonStripsCodeFenceValidatesCategoryAndHandlesConflictingPrices() {
        UUID validCat = UUID.fromString("c3333333-3333-3333-3333-333333333333");
        String fenced = """
                ```json
                {
                  "semanticQuery": "tai nghe chong on",
                  "categoryId": "c3333333-3333-3333-3333-333333333333",
                  "minPriceVnd": 100000,
                  "maxPriceVnd": 1000000
                }
                ```
                """;

        ParsedSearchIntent parsed = client.parseIntentJson(fenced, "fallback", Set.of(validCat));
        assertEquals("tai nghe chong on", parsed.semanticQuery());
        assertEquals(validCat, parsed.categoryId());
        assertEquals(100000L, parsed.minPriceVnd());
        assertEquals(1000000L, parsed.maxPriceVnd());

        String hallucinated = """
                {
                  "semanticQuery": "",
                  "categoryId": "99999999-9999-9999-9999-999999999999",
                  "minPriceVnd": 900000,
                  "maxPriceVnd": 200000
                }
                """;
        ParsedSearchIntent sanitized = client.parseIntentJson(hallucinated, "fallback query", Set.of(validCat));
        assertEquals("fallback query", sanitized.semanticQuery());
        assertNull(sanitized.categoryId());
        assertNull(sanitized.minPriceVnd());
        assertNull(sanitized.maxPriceVnd());
    }

    @Test
    void extractCandidateTextSkipsThoughtParts() {
        String raw = """
                {
                  "candidates": [{
                    "content": {
                      "parts": [
                        {"text": "internal reasoning", "thought": true},
                        {"text": "{\\"semanticQuery\\": \\"ao khoac\\"}"}
                      ]
                    }
                  }]
                }
                """;

        assertEquals("{\"semanticQuery\": \"ao khoac\"}", client.extractCandidateText(raw));
    }
}
