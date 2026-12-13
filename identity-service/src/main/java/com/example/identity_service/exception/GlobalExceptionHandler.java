package com.example.identity_service.exception;

import com.example.identity_service.config.RequestIdFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import com.example.identity_service.service.PermissionResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Turns every exception raised in Spring MVC into the API §3.3 error envelope.
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

	@ExceptionHandler(ApiException.class)
	ResponseEntity<Object> handleApiException(ApiException ex, WebRequest request) {
		return respond(ex.code(), ex.getMessage(), ex.details(), new HttpHeaders(), ex.code().status(), request);
	}

	@Autowired(required = false)
	private PermissionResolver permissions;

	/**
	 * {@code @PreAuthorize} denials happen inside MVC, after the security filters. A banned account asking for
	 * something outside its obligations' allowlist gets {@code ACCOUNT_BANNED} (API §4.1), anyone else
	 * {@code FORBIDDEN}.
	 */
	@ExceptionHandler(AccessDeniedException.class)
	ResponseEntity<Object> handleAccessDenied(AccessDeniedException ex, WebRequest request) {
		ErrorCode code = callerIsBanned() ? ErrorCode.ACCOUNT_BANNED : ErrorCode.FORBIDDEN;
		return respond(code, code.defaultMessage(), List.of(), new HttpHeaders(), code.status(), request);
	}

	private boolean callerIsBanned() {
		if (permissions == null
				|| !(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken token)) {
			return false;
		}
		try {
			return permissions.isBanned(UUID.fromString(token.getToken().getSubject()));
		}
		catch (IllegalArgumentException ex) {
			return false;
		}
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
		log.error("Unhandled exception ({})", ex.getClass().getSimpleName());
		ErrorCode code = ErrorCode.INTERNAL_ERROR;
		return respond(code, code.defaultMessage(), List.of(), new HttpHeaders(), code.status(), request);
	}

	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<Map<String, Object>> details = ex.getBindingResult().getFieldErrors().stream()
				.map(GlobalExceptionHandler::fieldDetail)
				.toList();
		ErrorCode code = ErrorCode.VALIDATION_ERROR;
		return respond(code, code.defaultMessage(), details, headers, code.status(), request);
	}

	/**
	 * Standard Spring MVC exceptions (malformed body, missing parameter, unknown path, wrong method, ...). They keep
	 * their HTTP status; the code comes from API §4.1, which has no dedicated code for e.g. 405/415.
	 */
	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
			HttpStatusCode statusCode, WebRequest request) {
		ErrorCode code = codeFor(statusCode);
		return respond(code, code.defaultMessage(), List.of(), headers, statusCode, request);
	}

	private static ErrorCode codeFor(HttpStatusCode status) {
		return switch (status.value()) {
			case 401 -> ErrorCode.UNAUTHENTICATED;
			case 403 -> ErrorCode.FORBIDDEN;
			case 404 -> ErrorCode.NOT_FOUND;
			case 429 -> ErrorCode.RATE_LIMITED;
			case 503 -> ErrorCode.SERVICE_UNAVAILABLE;
			default -> status.is5xxServerError() ? ErrorCode.INTERNAL_ERROR : ErrorCode.VALIDATION_ERROR;
		};
	}

	private static Map<String, Object> fieldDetail(FieldError error) {
		Map<String, Object> detail = new LinkedHashMap<>();
		detail.put("field", error.getField());
		detail.put("issue", toUpperSnake(error.getCode()));
		detail.put("message", error.getDefaultMessage());
		return detail;
	}

	private static String toUpperSnake(String constraint) {
		return constraint == null ? null : constraint.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase();
	}

	private static ResponseEntity<Object> respond(ErrorCode code, String message, List<Map<String, Object>> details,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		Object requestId = request.getAttribute(RequestIdFilter.ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
		ErrorResponse body = ErrorResponse.of(code, message, details, requestId != null ? requestId.toString() : null);
		return ResponseEntity.status(status).headers(headers).body(body);
	}

}
