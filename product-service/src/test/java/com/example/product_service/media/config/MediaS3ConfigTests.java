package com.example.product_service.media.config;

import com.example.product_service.media.service.S3MediaStorage;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class MediaS3ConfigTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(MediaS3Config.class)
            .withPropertyValues("product.media.region=ap-southeast-1", "product.media.bucket=role-media",
                    "product.media.endpoint=http://localhost:8333", "product.media.public-endpoint=http://localhost:8333",
                    "product.media.access-key=local-key", "product.media.secret-key=local-secret",
                    "product.media.upload-url-ttl=PT10M", "product.media.read-url-ttl=PT1H");

    @Test
    void bindingDefaultsToLocalAndAcceptsAwsMode() {
        context.run(ctx -> assertFalse(ctx.getBean(MediaProperties.class).awsMode()));
        context.withPropertyValues("product.media.aws-mode=true")
                .run(ctx -> assertTrue(ctx.getBean(MediaProperties.class).awsMode()));
    }


    @Test
    void composeEnvironmentKeyBindsThroughApplicationPlaceholder() throws Exception {
        String modeProperty = PropertiesLoaderUtils.loadAllProperties("application.properties")
                .getProperty("product.media.aws-mode");
        assertNotNull(modeProperty);
        context.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("media-environment-fixture",
                                Map.<String, Object>of("PRODUCT_MEDIA_AWS_MODE", "true"))))
                .withPropertyValues("product.media.aws-mode=" + modeProperty)
                .run(ctx -> assertTrue(ctx.getBean(MediaProperties.class).awsMode()));
    }
    @Test
    void awsSignsPutAndGetWithDefaultChainSessionCredentialsIgnoringLocalSettings() {
        withSessionCredentials(() -> {
            MediaProperties properties = properties(true, "not a valid URI");
            MediaS3Config config = new MediaS3Config();
            try (var client = config.s3Client(properties); var signer = config.s3Presigner(properties)) {
                var credentials = ((AwsCredentialsProvider) client.serviceClientConfiguration().credentialsProvider())
                        .resolveCredentials();
                assertEquals("fixture-session-key", credentials.accessKeyId());
                S3MediaStorage storage = new S3MediaStorage(mock(S3Client.class), signer, properties);
                assertAwsUrl(storage.presignUpload("tmp/product_media/image.png", "image/png", 12L).uploadUrl());
                assertAwsUrl(storage.resolveReadUrl("tmp/product_media/image.png"));
            }
        });
    }

    @Test
    void localSigningKeepsPathStyleAndStaticCredentialsEvenWhenSessionCredentialsExist() {
        withSessionCredentials(() -> {
            MediaProperties properties = properties(false, "http://localhost:8333");
            try (var signer = new MediaS3Config().s3Presigner(properties)) {
                S3MediaStorage storage = new S3MediaStorage(mock(S3Client.class), signer, properties);
                for (String url : new String[]{storage.presignUpload("tmp/product_media/image.png", "image/png", 12L).uploadUrl(),
                        storage.resolveReadUrl("tmp/product_media/image.png")}) {
                    URI uri = URI.create(url);
                    assertEquals("localhost", uri.getHost());
                    assertEquals(8333, uri.getPort());
                    assertEquals("/role-media/tmp/product_media/image.png", uri.getPath());
                    String query = URLDecoder.decode(uri.getRawQuery(), StandardCharsets.UTF_8);
                    assertTrue(query.contains("X-Amz-Credential=local-key/"));
                    assertFalse(query.contains("X-Amz-Security-Token"));
                }
            }
        });
    }

    private static void assertAwsUrl(String url) {
        URI uri = URI.create(url);
        assertEquals("https", uri.getScheme());
        assertEquals("role-media.s3.ap-southeast-1.amazonaws.com", uri.getHost());
        assertEquals("/tmp/product_media/image.png", uri.getPath());
        String query = URLDecoder.decode(uri.getRawQuery(), StandardCharsets.UTF_8);
        assertTrue(query.contains("X-Amz-Credential=fixture-session-key/"));
        assertTrue(query.contains("/ap-southeast-1/s3/aws4_request"));
        assertTrue(query.contains("X-Amz-Security-Token=fixture-session-token"));
        assertFalse(query.contains("local-key"));
    }

    private static MediaProperties properties(boolean awsMode, String endpoint) {
        return new MediaProperties(endpoint, endpoint, "ap-southeast-1", "local-key", "local-secret", "role-media",
                Duration.ofMinutes(10), Duration.ofHours(1), awsMode);
    }

    private static void withSessionCredentials(Runnable action) {
        Map<String, String> fixture = Map.of("aws.accessKeyId", "fixture-session-key",
                "aws.secretAccessKey", "fixture-session-secret", "aws.sessionToken", "fixture-session-token");
        Map<String, String> previous = new HashMap<>();
        fixture.forEach((key, value) -> previous.put(key, System.getProperty(key)));
        try {
            fixture.forEach(System::setProperty);
            action.run();
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }
}
