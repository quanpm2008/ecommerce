package com.example.identity_service.config;

import com.example.identity_service.client.MediaStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class MediaConfigTests {

	private static final String ACCESS_KEY = "test-session-access-key";
	private static final String SECRET_KEY = "test-session-secret-key";
	private static final String SESSION_TOKEN = "test-session-token+/=";
	private static final String BUCKET = "identity-media-role-test";
	private static final String OBJECT_KEY = "avatars/test/avatar.png";

	private final Map<String, String> previousProperties = new LinkedHashMap<>();

	@BeforeEach
	void installSessionCredentials() {
		Map.of("aws.accessKeyId", ACCESS_KEY, "aws.secretAccessKey", SECRET_KEY, "aws.sessionToken", SESSION_TOKEN)
				.forEach((key, value) -> previousProperties.put(key, System.setProperty(key, value)));
	}

	@AfterEach
	void restoreSystemProperties() {
		previousProperties.forEach((key, value) -> {
			if (value == null) {
				System.clearProperty(key);
			}
			else {
				System.setProperty(key, value);
			}
		});
	}

	@Test
	void applicationDefaultsToLocalStorage() {
		bindingRunner(Map.of()).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBean(MediaProperties.class).awsMode()).isFalse();
		});
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void awsModeBindsExplicitly(boolean awsMode) {
		bindingRunner(Map.of())
				.withPropertyValues("identity.media.aws-mode=" + awsMode).run(context -> {
					assertThat(context).hasNotFailed();
					assertThat(context.getBean(MediaProperties.class).awsMode()).isEqualTo(awsMode);
				});
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void awsModeBindsComposeEnvironmentVariable(boolean awsMode) {
		bindingRunner(Map.of("IDENTITY_MEDIA_AWS_MODE", Boolean.toString(awsMode))).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBean(MediaProperties.class).awsMode()).isEqualTo(awsMode);
		});
	}

	@Test
	void awsClientAndRealPutAndGetSigningUseSessionCredentialsAndRegionalS3() {
		// These endpoints cannot be parsed; AWS mode must not even inspect local settings.
		MediaProperties properties = properties(true, "not a valid URI", "also not a valid URI");
		MediaConfig config = new MediaConfig();
		try (S3Client client = config.s3Client(properties); S3Presigner presigner = config.s3Presigner(properties)) {
			assertThat(client.serviceClientConfiguration().endpointOverride()).isEmpty();
			assertThat(client.serviceClientConfiguration().region().id()).isEqualTo("ap-southeast-1");
			assertThat(client.serviceClientConfiguration().credentialsProvider()).isInstanceOf(DefaultCredentialsProvider.class);
			assertThat(((AwsCredentialsProvider) client.serviceClientConfiguration().credentialsProvider()).resolveCredentials())
					.isInstanceOfSatisfying(AwsSessionCredentials.class, credentials -> {
						assertThat(credentials.accessKeyId()).isEqualTo(ACCESS_KEY);
						assertThat(credentials.sessionToken()).isEqualTo(SESSION_TOKEN);
					});

			S3Client bucketChecks = mock(S3Client.class);
			when(bucketChecks.headBucket(any(Consumer.class))).thenReturn(HeadBucketResponse.builder().build());
			MediaStorage storage = new MediaStorage(bucketChecks, presigner, properties, Clock.systemUTC());
			assertAwsUrl(storage.presignUpload(OBJECT_KEY, "image/png", 128).uploadUrl());
			assertAwsUrl(storage.readUrl(OBJECT_KEY));
		}
	}

	@Test
	void localSigningKeepsPublicEndpointPathStyleAndStaticCredentialsWithoutSessionToken() {
		MediaProperties properties = properties(false, "http://storage.internal:8333", "http://localhost:8333");
		MediaConfig config = new MediaConfig();
		try (S3Client client = config.s3Client(properties); S3Presigner presigner = config.s3Presigner(properties)) {
			assertThat(client.serviceClientConfiguration().endpointOverride()).contains(URI.create(properties.endpoint()));
			assertThat(((AwsCredentialsProvider) client.serviceClientConfiguration().credentialsProvider()).resolveCredentials().accessKeyId())
					.isEqualTo("local-access-key");
			S3Client bucketChecks = mock(S3Client.class);
			when(bucketChecks.headBucket(any(Consumer.class))).thenReturn(HeadBucketResponse.builder().build());
			MediaStorage storage = new MediaStorage(bucketChecks, presigner, properties, Clock.systemUTC());
			assertLocalUrl(storage.presignUpload(OBJECT_KEY, "image/png", 128).uploadUrl());
			assertLocalUrl(storage.readUrl(OBJECT_KEY));
		}
	}

	private static void assertAwsUrl(String signedUrl) {
		URI uri = URI.create(signedUrl);
		assertThat(uri.getScheme()).isEqualTo("https");
		assertThat(uri.getHost()).isEqualTo(BUCKET + ".s3.ap-southeast-1.amazonaws.com");
		assertThat(uri.getPath()).isEqualTo("/" + OBJECT_KEY);
		Map<String, String> query = query(uri);
		assertThat(query.get("X-Amz-Credential")).startsWith(ACCESS_KEY + "/").contains("/ap-southeast-1/s3/aws4_request");
		assertThat(query.get("X-Amz-Security-Token")).isEqualTo(SESSION_TOKEN);
		assertThat(query.get("X-Amz-Signature")).matches("[0-9a-f]{64}");
	}

	private static void assertLocalUrl(String signedUrl) {
		URI uri = URI.create(signedUrl);
		assertThat(uri.getScheme()).isEqualTo("http");
		assertThat(uri.getHost()).isEqualTo("localhost");
		assertThat(uri.getPort()).isEqualTo(8333);
		assertThat(uri.getPath()).isEqualTo("/" + BUCKET + "/" + OBJECT_KEY);
		assertThat(query(uri)).doesNotContainKey("X-Amz-Security-Token");
		assertThat(query(uri).get("X-Amz-Credential")).startsWith("local-access-key/");
	}

	private static Map<String, String> query(URI uri) {
		return Arrays.stream(uri.getRawQuery().split("&")).map(value -> value.split("=", 2))
				.collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
						pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
	}

	private static MediaProperties properties(boolean awsMode, String endpoint, String publicEndpoint) {
		return new MediaProperties(endpoint, publicEndpoint, "ap-southeast-1", "local-access-key", "local-secret-key",
				BUCKET, Duration.ofMinutes(10), Duration.ofHours(1), 2_097_152, awsMode);
	}

	private static ApplicationContextRunner bindingRunner(Map<String, Object> environment) {
		return new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
				.withInitializer(context -> context.getEnvironment().getPropertySources().replace(
						StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
						new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
								environment)));
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(MediaProperties.class)
	@PropertySource("classpath:application.properties")
	static class PropertiesConfiguration {
	}

}
