package com.example.payment_service.client.vnpay;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.databind.JsonNode;

public final class VnpaySigner {
    private static final String HMAC_SHA512 = "HmacSHA512";

    private VnpaySigner() {
    }

    public static String hmacSha512Hex(String secret, String data) {
        return HexFormat.of().formatHex(hmacSha512Bytes(secret, data));
    }

    public static boolean verifyHmacSha512(String secret, String data, String expectedHex) {
        if (secret == null || secret.isBlank() || data == null || expectedHex == null
                || !expectedHex.matches("[0-9a-fA-F]{128}")) {
            return false;
        }
        try {
            byte[] computed = hmacSha512Bytes(secret, data);
            byte[] provided = HexFormat.of().parseHex(expectedHex);
            return MessageDigest.isEqual(computed, provided);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static String buildSignedQuery(Map<String, String> params, String secret) {
        String canonical = canonicalQueryData(params);
        String hash = hmacSha512Hex(secret, canonical);
        return canonical + "&vnp_SecureHash=" + hash;
    }

    public static boolean verifyQueryParams(Map<String, String> params, String secret) {
        if (params == null || params.isEmpty()) {
            return false;
        }
        String secureHash = params.get("vnp_SecureHash");
        if (secureHash == null || secureHash.isBlank()) {
            return false;
        }
        return verifyHmacSha512(secret, canonicalQueryData(params), secureHash);
    }

    public static byte[] canonicalDigestBytes(Map<String, String> params) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(canonicalQueryData(params).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unexpected) {
            throw new IllegalStateException("SHA-256 unavailable", unexpected);
        }
    }

    public static String signPipe(String secret, String... fields) {
        return hmacSha512Hex(secret, pipeData(fields));
    }

    public static boolean verifyPipe(String secret, String expectedHash, String... fields) {
        return verifyHmacSha512(secret, pipeData(fields), expectedHash);
    }

    public static boolean verifyQueryDrResponse(JsonNode response, String secret) {
        if (response == null) {
            return false;
        }
        String secureHash = text(response, "vnp_SecureHash");
        if (secureHash.isBlank()) {
            return false;
        }
        String[] base13 = {
                text(response, "vnp_ResponseId"),
                text(response, "vnp_Command"),
                text(response, "vnp_ResponseCode"),
                text(response, "vnp_Message"),
                text(response, "vnp_TmnCode"),
                text(response, "vnp_TxnRef"),
                text(response, "vnp_Amount"),
                text(response, "vnp_BankCode"),
                text(response, "vnp_PayDate"),
                text(response, "vnp_TransactionNo"),
                text(response, "vnp_TransactionType"),
                text(response, "vnp_TransactionStatus"),
                text(response, "vnp_OrderInfo")
        };
        String promoCode = text(response, "vnp_PromotionCode");
        String promoAmount = text(response, "vnp_PromotionAmount");
        if (verifyPipe(secret, secureHash,
                base13[0], base13[1], base13[2], base13[3], base13[4], base13[5], base13[6],
                base13[7], base13[8], base13[9], base13[10], base13[11], base13[12],
                promoCode, promoAmount)) {
            return true;
        }
        return !response.has("vnp_PromotionCode") && !response.has("vnp_PromotionAmount")
                && verifyPipe(secret, secureHash, base13);
    }

    public static boolean verifyRefundResponse(JsonNode response, String secret) {
        if (response == null) {
            return false;
        }
        String secureHash = text(response, "vnp_SecureHash");
        if (secureHash.isBlank()) {
            return false;
        }
        return verifyPipe(secret, secureHash,
                text(response, "vnp_ResponseId"),
                text(response, "vnp_Command"),
                text(response, "vnp_ResponseCode"),
                text(response, "vnp_Message"),
                text(response, "vnp_TmnCode"),
                text(response, "vnp_TxnRef"),
                text(response, "vnp_Amount"),
                text(response, "vnp_TransactionNo"),
                text(response, "vnp_TransactionType"),
                text(response, "vnp_TransactionStatus"),
                text(response, "vnp_OrderInfo"));
    }

    public static Map<String, String> parseRawQueryParams(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? decode(pair.substring(0, eq)) : decode(pair);
            String value = eq >= 0 ? decode(pair.substring(eq + 1)) : "";
            if (!key.isEmpty()) {
                result.put(key, value);
            }
        }
        return result;
    }

    public static String pipeData(String... fields) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                builder.append('|');
            }
            if (fields[i] != null) {
                builder.append(fields[i]);
            }
        }
        return builder.toString();
    }

    public static String canonicalQueryData(Map<String, String> params) {
        TreeMap<String, String> sorted = new TreeMap<>();
        if (params != null) {
            for (var entry : params.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (key == null || key.isBlank() || value == null || value.isEmpty()
                        || "vnp_SecureHash".equals(key) || "vnp_SecureHashType".equals(key)) {
                    continue;
                }
                sorted.put(key, value);
            }
        }
        StringBuilder builder = new StringBuilder();
        boolean first = true;
        for (var entry : sorted.entrySet()) {
            if (!first) {
                builder.append('&');
            }
            first = false;
            builder.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
        }
        return builder.toString();
    }

    private static byte[] hmacSha512Bytes(String secret, String data) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("VNPay hash secret is required");
        }
        try {
            Mac mac = Mac.getInstance(HMAC_SHA512);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA512));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unexpected) {
            throw new IllegalStateException("HmacSHA512 unavailable", unexpected);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        return value.asString("");
    }
}
