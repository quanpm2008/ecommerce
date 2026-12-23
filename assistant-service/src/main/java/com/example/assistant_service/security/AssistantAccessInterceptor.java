package com.example.assistant_service.security;

import com.example.assistant_service.client.IdentityGateway;
import com.example.assistant_service.common.error.ApiException;
import com.example.assistant_service.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Enforces ADR 0005 access control on every /api/** request:
 * only authenticated CUSTOMER and SELLER users with an active session may use the assistant.
 */
@Component
public class AssistantAccessInterceptor implements HandlerInterceptor {

	public static final String PRINCIPAL_ATTRIBUTE = "assistant.authenticatedPrincipal";
	private static final Set<String> ALLOWED_ACCOUNT_TYPES = Set.of("CUSTOMER", "SELLER");

	private final IdentityGateway identity;

	public AssistantAccessInterceptor(@Lazy IdentityGateway identity) {
		this.identity = identity;
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		String token = bearerToken(request.getHeader(HttpHeaders.AUTHORIZATION));
		AssistantPrincipal principal = authorize(identity.authorizationContext(token), token);
		request.setAttribute(PRINCIPAL_ATTRIBUTE, principal);
		return true;
	}

	static AssistantPrincipal authorize(IdentityGateway.AuthorizationContext context, String token) {
		if (context == null || context.userId() == null) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		if ("DISABLED".equals(context.userStatus()) || "DISABLED".equals(context.accountStatus())) {
			throw new ApiException(ErrorCode.ACCOUNT_DISABLED);
		}
		if (!context.sessionActive()) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		if (!"ACTIVE".equals(context.userStatus())
				|| !("ACTIVE".equals(context.accountStatus()) || "BANNED".equals(context.accountStatus()))) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		if (!ALLOWED_ACCOUNT_TYPES.contains(context.accountType())) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		return new AssistantPrincipal(context.userId(), context.accountType(), context.accountStatus(), token);
	}

	private static String bearerToken(String authorization) {
		if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		String token = authorization.substring(7).strip();
		if (token.isEmpty() || token.chars().anyMatch(Character::isWhitespace)) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		return token;
	}
}
