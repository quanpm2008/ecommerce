package com.example.product_service.ai.client;

import com.example.product_service.ai.dto.CategoryOption;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;

import java.util.List;

/**
 * Replaceable boundary interface for embedding generation and search intent extraction.
 */
public interface AiProviderClient {

    /** Returns true when AI features are enabled and credentials are configured. */
    boolean isAvailable();

    /** Generates a normalized vector embedding for the given text and retrieval task type. */
    float[] embedText(String text, EmbeddingTaskType taskType);

    /** Extracts structured category and price filters from a natural language query. */
    ParsedSearchIntent parseSearchIntent(String query, List<CategoryOption> categories);
}
