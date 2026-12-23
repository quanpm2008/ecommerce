package com.example.assistant_service.common.error;

import com.example.assistant_service.common.web.RequestIdFilter;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

	@ExceptionHandler(ApiException.class)
	ResponseEntity<Object> handleApi(ApiException ex, WebRequest request) {
		HttpHeaders headers = new HttpHeaders();
		if (ex.code() == ErrorCode.RATE_LIMITED) {
			headers.add("Retry-After", "60");
		}
		return build(ex.code(), ex.getMessage(), ex.details(), ex.code().status(), headers, request);
	}

	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(
			MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<Map<String, Object>> details = ex.getBindingResult().getFieldErrors().stream()
				.map(err -> Map.<String, Object>of(
						"field", err.getField(),
						"issue", "INVALID_VALUE",
						"message", err.getDefaultMessage() == null ? "Invalid field" : err.getDefaultMessage()))
				.toList();
		return build(ErrorCode.VALIDATION_ERROR, ErrorCode.VALIDATION_ERROR.defaultMessage(), details,
				HttpStatus.BAD_REQUEST, headers, request);
	}

	@Override
	protected ResponseEntity<Object> handleHttpMessageNotReadable(
			HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		return build(ErrorCode.VALIDATION_ERROR, "Malformed JSON request body", List.of(),
				HttpStatus.BAD_REQUEST, headers, request);
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<Object> handleTypeMismatch(MethodArgumentTypeMismatchException ex, WebRequest request) {
		return handleApi(ApiException.forField(
				ErrorCode.VALIDATION_ERROR, ex.getName(), "INVALID_FORMAT", "Invalid parameter format"), request);
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
		logger.error("Assistant request failed: " + ex.getClass().getSimpleName());
		return build(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage(), List.of(),
				HttpStatus.INTERNAL_SERVER_ERROR, new HttpHeaders(), request);
	}

	@Override
	protected ResponseEntity<Object> handleExceptionInternal(
			Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		ErrorCode code = switch (status.value()) {
			case 401 -> ErrorCode.UNAUTHENTICATED;
			case 403 -> ErrorCode.FORBIDDEN;
			case 404 -> ErrorCode.NOT_FOUND;
			case 429 -> ErrorCode.RATE_LIMITED;
			case 503 -> ErrorCode.SERVICE_UNAVAILABLE;
			default -> status.is5xxServerError() ? ErrorCode.INTERNAL_ERROR : ErrorCode.VALIDATION_ERROR;
		};
		return build(code, code.defaultMessage(), List.of(), status, headers, request);
	}

	private ResponseEntity<Object> build(
			ErrorCode code, String message, List<Map<String, Object>> details,
			HttpStatusCode status, HttpHeaders headers, WebRequest request) {
		Object id = request.getAttribute(RequestIdFilter.ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
		return ResponseEntity.status(status).headers(headers)
				.body(new Envelope(new Body(code.name(), message, details, id == null ? null : id.toString())));
	}

	record Envelope(Body error) {}

	record Body(String code, String message, List<Map<String, Object>> details, String requestId) {}
}
