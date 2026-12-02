package com.example.identity_service.controller;

import com.example.identity_service.client.MediaStorage;
import com.example.identity_service.config.MediaProperties;
import com.example.identity_service.entity.AccountType;
import com.example.identity_service.entity.Seller;
import com.example.identity_service.entity.User;
import com.example.identity_service.exception.GlobalExceptionHandler;
import com.example.identity_service.repository.CustomerAddressRepository;
import com.example.identity_service.repository.CustomerRepository;
import com.example.identity_service.repository.SellerApplicationRepository;
import com.example.identity_service.repository.SellerRepository;
import com.example.identity_service.repository.UserRepository;
import com.example.identity_service.security.TokenClaims;
import com.example.identity_service.service.AccountService;
import com.example.identity_service.service.Avatars;
import com.example.identity_service.service.PasswordService;
import com.example.identity_service.service.PermissionResolver;
import com.example.identity_service.service.SelfProfileAssembler;
import com.example.identity_service.service.SellerDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real media callers and the API error handler, without a database, AWS calls or an application context. */
class MediaUnavailableEndpointsTests {

	private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final String UPLOAD_PATH = "/api/v1/identity/media/upload-urls";
	private static final String UPLOAD_BODY = """
			{"files":[{"fileName":"avatar.png","mimeType":"image/png","sizeBytes":128,"purpose":"AVATAR"}]}
			""";

	private final S3Client s3 = mock(S3Client.class);
	private final S3Presigner presigner = mock(S3Presigner.class);
	private SecurityContext previousSecurityContext;
	private MockMvc mvc;

	@BeforeEach
	void setUpCallers() {
		previousSecurityContext = SecurityContextHolder.getContext();
		SecurityContext context = SecurityContextHolder.createEmptyContext();
		Jwt jwt = Jwt.withTokenValue("test-token").header("alg", "RS256").subject(USER_ID.toString())
				.claim(TokenClaims.SESSION_ID, "22222222-2222-2222-2222-222222222222").build();
		context.setAuthentication(new JwtAuthenticationToken(jwt));
		SecurityContextHolder.setContext(context);

		MediaProperties properties = new MediaProperties("ignored", "ignored", "ap-southeast-1", "ignored", "ignored",
				"identity-media-test", Duration.ofMinutes(10), Duration.ofHours(1), 2_097_152, true);
		MediaStorage storage = new MediaStorage(s3, presigner, properties, Clock.systemUTC());
		Avatars avatars = new Avatars(storage, properties);
		UserRepository users = mock(UserRepository.class);
		CustomerRepository customers = mock(CustomerRepository.class);
		SellerRepository sellers = mock(SellerRepository.class);
		User user = mock(User.class);
		when(user.getUserId()).thenReturn(USER_ID);
		when(user.getAccountType()).thenReturn(AccountType.CUSTOMER);
		when(user.getAvatarObjectKey()).thenReturn("avatars/" + USER_ID + "/avatar.png");
		when(users.findById(USER_ID)).thenReturn(Optional.of(user));
		when(customers.findById(USER_ID)).thenReturn(Optional.empty());
		when(sellers.findById(USER_ID)).thenReturn(Optional.empty());
		Seller seller = mock(Seller.class);
		when(seller.getUser()).thenReturn(user);
		when(sellers.findPublicById(USER_ID)).thenReturn(Optional.of(seller));
		SelfProfileAssembler profiles = new SelfProfileAssembler(users, customers, mock(CustomerAddressRepository.class),
				sellers, mock(SellerApplicationRepository.class), mock(PermissionResolver.class), storage);
		AccountService accounts = new AccountService(users, customers, sellers, avatars, profiles);

		mvc = MockMvcBuilders.standaloneSetup(new MediaController(accounts, avatars, storage),
				new AccountController(mock(PasswordService.class), accounts),
				new PublicSellerController(new SellerDirectory(sellers, storage)))
				.setControllerAdvice(new GlobalExceptionHandler())
				.setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
				.build();
	}

	@AfterEach
	void restoreAuthentication() {
		SecurityContextHolder.setContext(previousSecurityContext);
	}

	@ParameterizedTest
	@ValueSource(ints = { 403, 404 })
	void awsHeadFailureReturnsStorage503WithoutCreatingBucket(int statusCode) throws Exception {
		when(s3.headBucket(any(Consumer.class)))
				.thenThrow(S3Exception.builder().statusCode(statusCode).message("Bucket unavailable").build());

		mvc.perform(post(UPLOAD_PATH).contentType(MediaType.APPLICATION_JSON).content(UPLOAD_BODY))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));

		verify(s3).headBucket(any(Consumer.class));
		verifyNoMoreInteractions(s3);
		verifyNoInteractions(presigner);
	}

	@Test
	void uploadSigningFailureReturnsStorage503() throws Exception {
		when(presigner.presignPutObject(any(Consumer.class)))
				.thenThrow(SdkClientException.create("Session credentials unavailable"));

		mvc.perform(post(UPLOAD_PATH).contentType(MediaType.APPLICATION_JSON).content(UPLOAD_BODY))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/v1/identity/users/me", "/api/v1/identity/sellers/11111111-1111-1111-1111-111111111111" })
	void profileAndPublicSellerReadSigningFailuresReturnStorage503(String path) throws Exception {
		when(presigner.presignGetObject(any(Consumer.class)))
				.thenThrow(SdkClientException.create("Session credentials unavailable"));

		mvc.perform(get(path))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));
		verifyNoInteractions(s3);
	}

}
