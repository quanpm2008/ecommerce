package com.example.product_service.ai.client;

import com.example.product_service.ai.dto.CategoryOption;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Fallback no-op client used when {@code product.ai.enabled=false}.
 */
@Component
@ConditionalOnProperty(prefix = "product.ai", name = "enabled", havingValue = "false", matchIfMissing = true)
public class NoOpAiProviderClient implements AiProviderClient {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public float[] embedText(String text, EmbeddingTaskType taskType) {
        throw new AiProviderException("AI provider is disabled", false);
    }

    @Override
    public ParsedSearchIntent parseSearchIntent(String query, List<CategoryOption> categories) {
        return new ParsedSearchIntent(query, null, null, null);
    }
}
