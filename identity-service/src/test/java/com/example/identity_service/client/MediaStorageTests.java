package com.example.identity_service.client;

import com.example.identity_service.config.MediaProperties;
import com.example.identity_service.exception.ApiException;
import com.example.identity_service.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MediaStorageTests {

	private final S3Client s3 = mock(S3Client.class);
	private final S3Presigner presigner = S3Presigner.builder()
			.region(Region.US_EAST_1)
			.endpointOverride(URI.create("http://localhost:8333"))
			.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-key", "test-secret")))
			.serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
			.build();

	@AfterEach
	void closePresigner() {
		presigner.close();
	}

	@ParameterizedTest
	@MethodSource("headFailures")
	void awsHeadFailureIs503AndNeverCreatesABucket(SdkException failure) {
		when(s3.headBucket(any(Consumer.class))).thenThrow(failure);
		MediaStorage storage = storage(true, presigner);

		assertUnavailable(() -> storage.presignUpload("avatars/test/image.png", "image/png", 128));

		verify(s3).headBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
	}

	@Test
	void awsRetriesFailedHeadAndCachesOnlySuccessfulHead() {
		when(s3.headBucket(any(Consumer.class)))
				.thenThrow(S3Exception.builder().statusCode(403).message("Denied").build())
				.thenReturn(HeadBucketResponse.builder().build());
		MediaStorage storage = storage(true, presigner);

		assertUnavailable(() -> storage.presignUpload("avatars/test/first.png", "image/png", 128));
		assertThat(storage.presignUpload("avatars/test/second.png", "image/png", 128).objectKey())
				.isEqualTo("avatars/test/second.png");
		storage.presignUpload("avatars/test/third.png", "image/png", 128);

		verify(s3, times(2)).headBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
	}

	@ParameterizedTest
	@MethodSource("missingBuckets")
	void localMissingBucketIsCreatedAndThenCached(SdkException failure) {
		when(s3.headBucket(any(Consumer.class))).thenThrow(failure);
		MediaStorage storage = storage(false, presigner);

		storage.presignUpload("avatars/test/first.png", "image/png", 128);
		storage.presignUpload("avatars/test/second.png", "image/png", 128);

		verify(s3).headBucket(any(Consumer.class));
		verify(s3).createBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
	}

	@Test
	void failedLocalCreationRemainsUnavailableAndRetries() {
		when(s3.headBucket(any(Consumer.class)))
				.thenThrow(NoSuchBucketException.builder().message("Missing").build());
		when(s3.createBucket(any(Consumer.class)))
				.thenThrow(SdkClientException.create("Storage unreachable"))
				.thenReturn(software.amazon.awssdk.services.s3.model.CreateBucketResponse.builder().build());
		MediaStorage storage = storage(false, presigner);

		assertUnavailable(() -> storage.presignUpload("avatars/test/first.png", "image/png", 128));
		storage.presignUpload("avatars/test/second.png", "image/png", 128);

		verify(s3, times(2)).headBucket(any(Consumer.class));
		verify(s3, times(2)).createBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
	}

	@Test
	void uploadCredentialOrSigningFailureIs503() {
		S3Presigner failingPresigner = mock(S3Presigner.class);
		when(failingPresigner.presignPutObject(any(Consumer.class)))
				.thenThrow(SdkClientException.create("Session credentials unavailable"));

		assertUnavailable(() -> storage(true, failingPresigner).presignUpload("avatars/test/image.png", "image/png", 128));
		verify(s3).headBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
	}

	@Test
	void readCredentialOrSigningFailureIs503WithoutBucketNetworkCall() {
		S3Presigner failingPresigner = mock(S3Presigner.class);
		when(failingPresigner.presignGetObject(any(Consumer.class)))
				.thenThrow(SdkClientException.create("Session credentials unavailable"));

		assertUnavailable(() -> storage(true, failingPresigner).readUrl("avatars/test/image.png"));
		verifyNoInteractions(s3);
	}

	private MediaStorage storage(boolean awsMode, S3Presigner signer) {
		MediaProperties properties = new MediaProperties("http://localhost:8333", "http://localhost:8333", "us-east-1",
				"test-key", "test-secret", "identity-media-test", Duration.ofMinutes(10), Duration.ofHours(1), 2_097_152,
				awsMode);
		return new MediaStorage(s3, signer, properties, Clock.systemUTC());
	}

	private static void assertUnavailable(Runnable operation) {
		assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApiException.class, exception -> {
			assertThat(exception.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
			assertThat(exception.code().status().value()).isEqualTo(503);
		});
	}

	private static Stream<SdkException> headFailures() {
		return Stream.concat(Stream.of(S3Exception.builder().statusCode(403).message("Denied").build(),
				SdkClientException.create("Storage unreachable")), missingBuckets());
	}

	private static Stream<SdkException> missingBuckets() {
		return Stream.of(S3Exception.builder().statusCode(404).message("Missing").build(),
				NoSuchBucketException.builder().message("Missing").build());
	}

}
