package com.example.assistant_service.client;

import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import com.example.assistant_service.common.web.ApiResponse;
import com.example.assistant_service.config.AssistantProperties;
import feign.FeignException;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class FeignIdentityGateway implements IdentityGateway {
	private static final Set<String> ACCOUNT_TYPES = Set.of("CUSTOMER", "SELLER", "ADMIN");
	private static final Set<String> ACCOUNT_STATUSES = Set.of("ACTIVE", "BANNED", "DISABLED");
	private static final Set<String> USER_STATUSES = Set.of("ACTIVE", "DISABLED");

	private final IdentityClient client;
	private final JsonMapper json;
	private final String serviceToken;

	public FeignIdentityGateway(IdentityClient client, JsonMapper json, AssistantProperties properties) {
		this.client = client;
		this.json = json;
		this.serviceToken = properties.internal().serviceToken();
	}

	@Override
	public AuthorizationContext authorizationContext(String accessToken) {
		if (accessToken == null || accessToken.isBlank()) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		if (serviceToken == null || serviceToken.isBlank() || serviceToken.length() < 32) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		ApiResponse<AuthorizationContext> response;
		try {
			response = client.authorizationContext("Bearer " + accessToken, serviceToken);
		}
		catch (FeignException ex) {
			if (ex.status() == 401) {
				throw new ApiException(tokenError(ex));
			}
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		catch (RuntimeException ex) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		if (response == null || response.data() == null) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		AuthorizationContext context = response.data();
		if (context.userId() == null || !contains(ACCOUNT_TYPES, context.accountType())
				|| !contains(ACCOUNT_STATUSES, context.accountStatus())
				|| !contains(USER_STATUSES, context.userStatus())
				|| context.permissions() == null) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		return context;
	}

	private ErrorCode tokenError(FeignException exception) {
		try {
			String code = json.readTree(exception.contentUTF8()).path("error").path("code").asString();
			return switch (code) {
				case "UNAUTHENTICATED" -> ErrorCode.UNAUTHENTICATED;
				case "TOKEN_EXPIRED" -> ErrorCode.TOKEN_EXPIRED;
				case "TOKEN_STALE" -> ErrorCode.TOKEN_STALE;
				default -> ErrorCode.SERVICE_UNAVAILABLE;
			};
		}
		catch (RuntimeException ex) {
			return ErrorCode.SERVICE_UNAVAILABLE;
		}
	}

	private static boolean contains(Set<String> allowed, String value) {
		return value != null && allowed.contains(value);
	}
}
