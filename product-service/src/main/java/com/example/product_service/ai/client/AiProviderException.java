package com.example.product_service.ai.client;

/**
 * Exception raised when an AI provider call fails, times out, or returns invalid output.
 */
public class AiProviderException extends RuntimeException {

    private final boolean rateLimited;

    public AiProviderException(String message, boolean rateLimited) {
        super(message);
        this.rateLimited = rateLimited;
    }

    public AiProviderException(String message, boolean rateLimited, Throwable cause) {
        super(message, cause);
        this.rateLimited = rateLimited;
    }

    public boolean isRateLimited() {
        return rateLimited;
    }
}
