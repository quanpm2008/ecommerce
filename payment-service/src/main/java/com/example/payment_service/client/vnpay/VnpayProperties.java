package com.example.payment_service.client.vnpay;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payment.vnpay")
public record VnpayProperties(
        String tmnCode,
        String hashSecret,
        URI payUrl,
        URI apiUrl,
        String returnUrlBase,
        String returnHandlerUrl,
        String version,
        String orderType,
        String locale,
        String defaultIp,
        Duration timeout,
        Boolean simulated,
        Boolean allowInsecureHttp
) {
    public static final URI DEFAULT_SANDBOX_PAY_URL = URI.create("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html");
    public static final URI DEFAULT_SANDBOX_API_URL = URI.create("https://sandbox.vnpayment.vn/merchant_webapi/api/transaction");

    public VnpayProperties {
        payUrl = payUrl != null ? payUrl : DEFAULT_SANDBOX_PAY_URL;
        apiUrl = apiUrl != null ? apiUrl : DEFAULT_SANDBOX_API_URL;
        returnUrlBase = isBlank(returnUrlBase) ? "http://localhost:5173/checkout" : stripTrailingSlash(returnUrlBase.trim());
        returnHandlerUrl = isBlank(returnHandlerUrl) ? null : returnHandlerUrl.trim();
        version = isBlank(version) ? "2.1.0" : version.trim();
        orderType = isBlank(orderType) ? "other" : orderType.trim();
        locale = isBlank(locale) ? "vn" : locale.trim();
        defaultIp = isBlank(defaultIp) ? "127.0.0.1" : defaultIp.trim();
        timeout = timeout != null && timeout.isPositive() ? timeout : Duration.ofSeconds(10);
        simulated = simulated != null ? simulated : Boolean.TRUE;
        allowInsecureHttp = allowInsecureHttp != null ? allowInsecureHttp : Boolean.FALSE;
    }

    public boolean isSimulated() {
        return Boolean.TRUE.equals(simulated);
    }

    public boolean isAllowInsecureHttp() {
        return Boolean.TRUE.equals(allowInsecureHttp);
    }

    public void validateConfigured() {
        if (isBlank(tmnCode)) {
            throw new IllegalArgumentException("payment.vnpay.tmn-code is required when payment.provider.type=vnpay");
        }
        if (isBlank(hashSecret)) {
            throw new IllegalArgumentException("payment.vnpay.hash-secret is required when payment.provider.type=vnpay");
        }
        validateEndpoint(payUrl, "payment.vnpay.pay-url", isAllowInsecureHttp());
        validateEndpoint(apiUrl, "payment.vnpay.api-url", isAllowInsecureHttp());
    }

    private static void validateEndpoint(URI uri, String name, boolean allowInsecureHttp) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(name + " must be a valid HTTP(S) URI");
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        boolean allowedHttp = allowInsecureHttp && "http".equalsIgnoreCase(uri.getScheme());
        if (!https && !allowedHttp && !isLoopbackHttp(uri)) {
            throw new IllegalArgumentException(name + " must use HTTPS outside loopback tests");
        }
    }

    private static boolean isLoopbackHttp(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme())
                && ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost())
                || "[::1]".equals(uri.getHost()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String stripTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
