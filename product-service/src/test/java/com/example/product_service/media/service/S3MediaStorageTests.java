package com.example.product_service.media.service;

import com.example.product_service.media.config.MediaProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;

import java.net.URI;
import java.time.Duration;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class S3MediaStorageTests {
    @Mock S3Client client;
    @Mock S3Presigner signer;

    @Test
    void awsHeadFailuresReturn503AndNeverCreateBucket() {
        for (RuntimeException failure : new RuntimeException[]{
                S3Exception.builder().statusCode(403).message("denied").build(),
                S3Exception.builder().statusCode(404).message("missing").build(),
                NoSuchBucketException.builder().message("missing").build(),
                SdkClientException.create("unreachable")}) {
            reset(client, signer);
            when(client.headBucket(anyHead())).thenThrow(failure);
            assertUnavailable(() -> storage(true).presignUpload("tmp/product_media/image.png", "image/png", 12L));
            verify(client).headBucket(anyHead());
            verifyNoMoreInteractions(client);
            verifyNoInteractions(signer);
        }
    }

    @Test
    void failedHeadIsRetriedAndOnlySuccessfulHeadIsCached() throws Exception {
        when(client.headBucket(anyHead())).thenThrow(SdkClientException.create("unreachable"))
                .thenReturn(HeadBucketResponse.builder().build());
        stubUpload();
        S3MediaStorage storage = storage(true);
        assertUnavailable(() -> storage.presignUpload("key", "image/png", 12L));
        assertEquals("https://example.test/upload", storage.presignUpload("key", "image/png", 12L).uploadUrl());
        storage.presignUpload("key", "image/png", 12L);
        verify(client, times(2)).headBucket(anyHead());
        verifyNoMoreInteractions(client);
    }

    @Test
    void localMissingBucketIsCreatedAndCached() throws Exception {
        when(client.headBucket(anyHead())).thenThrow(NoSuchBucketException.builder().message("missing").build());
        stubUpload();
        S3MediaStorage storage = storage(false);
        storage.presignUpload("key", "image/png", 12L);
        storage.presignUpload("key", "image/png", 12L);
        verify(client).headBucket(anyHead());
        verify(client).createBucket(org.mockito.ArgumentMatchers.<Consumer<software.amazon.awssdk.services.s3.model.CreateBucketRequest.Builder>>any());
        verifyNoMoreInteractions(client);
    }

    @Test
    void signingCredentialFailuresReturn503ForUploadAndRead() {
        when(signer.presignPutObject(org.mockito.ArgumentMatchers.<Consumer<PutObjectPresignRequest.Builder>>any()))
                .thenThrow(SdkClientException.create("credentials unavailable"));
        when(signer.presignGetObject(org.mockito.ArgumentMatchers.<Consumer<GetObjectPresignRequest.Builder>>any()))
                .thenThrow(SdkClientException.create("credentials unavailable"));
        S3MediaStorage storage = storage(true);
        assertUnavailable(() -> storage.presignUpload("key", "image/png", 12L));
        assertUnavailable(() -> storage.resolveReadUrl("key"));
    }

    private void stubUpload() throws Exception {
        PresignedPutObjectRequest result = mock(PresignedPutObjectRequest.class);
        when(result.url()).thenReturn(URI.create("https://example.test/upload").toURL());
        when(signer.presignPutObject(org.mockito.ArgumentMatchers.<Consumer<PutObjectPresignRequest.Builder>>any()))
                .thenReturn(result);
    }

    private S3MediaStorage storage(boolean awsMode) {
        return new S3MediaStorage(client, signer, new MediaProperties("http://localhost:8333", "http://localhost:8333",
                "ap-southeast-1", "local-key", "local-secret", "role-media", Duration.ofMinutes(10), Duration.ofHours(1), awsMode));
    }

    private static Consumer<HeadBucketRequest.Builder> anyHead() {
        return any();
    }

    private static void assertUnavailable(Runnable action) {
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(ResponseStatusException.class, action::run).getStatusCode());
    }
}
