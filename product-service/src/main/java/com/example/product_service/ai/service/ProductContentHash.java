package com.example.product_service.ai.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Builds canonical embedding input text and SHA-256 content hashes to avoid redundant re-indexing.
 */
public final class ProductContentHash {

    private static final int MAX_DESCRIPTION_CHARS = 2000;

    private ProductContentHash() {
    }

    public static String buildEmbeddingInput(String productName, String categoryName, String description) {
        String safeName = productName != null ? productName.trim() : "";
        String safeCat = categoryName != null ? categoryName.trim() : "";
        String safeDesc = description != null ? description.trim() : "";
        if (safeDesc.length() > MAX_DESCRIPTION_CHARS) {
            safeDesc = safeDesc.substring(0, MAX_DESCRIPTION_CHARS);
        }
        return "Tên sản phẩm: " + safeName
                + "\nDanh mục: " + safeCat
                + "\nMô tả: " + safeDesc;
    }

    public static String sha256(String canonicalInput) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalInput.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
