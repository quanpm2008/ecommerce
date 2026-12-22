package com.example.identity_service.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code identity.media.*}: local S3-compatible storage by default, or AWS S3 using the runtime credential chain
 * when {@code awsMode} is enabled. The local {@code publicEndpoint} is the browser-facing host used for signing.
 */
@ConfigurationProperties("identity.media")
public record MediaProperties(String endpoint, String publicEndpoint, String region, String accessKey,
		String secretKey, String bucket, Duration uploadUrlTtl, Duration readUrlTtl, long avatarMaxBytes, boolean awsMode) {
}
