package com.example.assistant_service.common.error;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
	VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "Invalid request data"),
	UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Not logged in or token is invalid"),
	TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "Access token has expired"),
	TOKEN_STALE(HttpStatus.UNAUTHORIZED, "Refresh the access token"),
	FORBIDDEN(HttpStatus.FORBIDDEN, "Permission denied"),
	ACCOUNT_DISABLED(HttpStatus.FORBIDDEN, "Account is disabled"),
	NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
	RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Too many assistant requests. Try again later."),
	SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Assistant service is temporarily busy or unavailable"),
	INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");

	private final HttpStatus status;
	private final String message;

	ErrorCode(HttpStatus status, String message) {
		this.status = status;
		this.message = message;
	}

	public HttpStatus status() {
		return status;
	}

	public String defaultMessage() {
		return message;
	}
}
