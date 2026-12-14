package com.example.assistant_service.common.error;

import java.util.List;
import java.util.Map;

public class ApiException extends RuntimeException {
	private final ErrorCode code;
	private final List<Map<String, Object>> details;

	public ApiException(ErrorCode code) {
		this(code, code.defaultMessage(), List.of());
	}

	public ApiException(ErrorCode code, String message) {
		this(code, message, List.of());
	}

	public ApiException(ErrorCode code, List<Map<String, Object>> details) {
		this(code, code.defaultMessage(), details);
	}

	public ApiException(ErrorCode code, String message, List<Map<String, Object>> details) {
		super(message);
		this.code = code;
		this.details = List.copyOf(details);
	}

	public static ApiException forField(ErrorCode code, String field, String issue, String message) {
		return new ApiException(code, message, List.of(Map.of("field", field, "issue", issue, "message", message)));
	}

	public ErrorCode code() {
		return code;
	}

	public List<Map<String, Object>> details() {
		return details;
	}
}
