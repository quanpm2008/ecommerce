package com.example.product_service.ai.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Phase 1 AI Smart Search (Gemini API + pgvector).
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "product.ai")
public class AiProperties {

    private boolean enabled = false;
    private String provider = "gemini";
    private String apiKey = "";
    private String baseUrl = "https://generativelanguage.googleapis.com";
    private String embeddingModel = "gemini-embedding-001";
    private int embeddingDimensions = 768;
    private String chatModel = "gemini-3.5-flash-lite";
    private int connectTimeoutMs = 1500;
    private int readTimeoutMs = 4500;
    private int syncBatchSize = 10;
    private long syncDelayMs = 60000L;
    private double maxVectorDistance = 0.55d;
}
