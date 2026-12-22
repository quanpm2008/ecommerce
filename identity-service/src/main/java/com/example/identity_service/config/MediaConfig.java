package com.example.identity_service.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * S3 clients for the media bucket. AWS uses the runtime credential chain and regional S3 endpoints; local storage
 * uses path-style addressing and checksums only when required for SeaweedFS. Building clients does not use the network.
 */
@Configuration(proxyBeanMethods = false)
public class MediaConfig {

	@Bean(destroyMethod = "close")
	S3Client s3Client(MediaProperties properties) {
		S3ClientBuilder builder = S3Client.builder().region(Region.of(properties.region()));
		if (properties.awsMode()) {
			builder.credentialsProvider(DefaultCredentialsProvider.builder().build());
		}
		else {
			builder.endpointOverride(URI.create(properties.endpoint()))
					.credentialsProvider(credentials(properties))
					.forcePathStyle(true)
					.requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
					.responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
		}
		return builder.build();
	}

	@Bean(destroyMethod = "close")
	S3Presigner s3Presigner(MediaProperties properties) {
		S3Presigner.Builder builder = S3Presigner.builder().region(Region.of(properties.region()));
		if (properties.awsMode()) {
			builder.credentialsProvider(DefaultCredentialsProvider.builder().build());
		}
		else {
			builder.endpointOverride(URI.create(properties.publicEndpoint()))
					.credentialsProvider(credentials(properties))
					.serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build());
		}
		return builder.build();
	}

	private static StaticCredentialsProvider credentials(MediaProperties properties) {
		return StaticCredentialsProvider.create(
				AwsBasicCredentials.create(properties.accessKey(), properties.secretKey()));
	}

}
