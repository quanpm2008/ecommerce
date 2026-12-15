package com.example.assistant_service.controller;

import com.example.assistant_service.common.web.ApiResponse;
import com.example.assistant_service.common.web.RequestIdFilter;
import com.example.assistant_service.dto.AssistantDtos.ChatRequest;
import com.example.assistant_service.dto.AssistantDtos.ChatResponse;
import com.example.assistant_service.dto.AssistantDtos.SessionDetailResponse;
import com.example.assistant_service.dto.AssistantDtos.SessionSummaryResponse;
import com.example.assistant_service.security.AssistantAccessInterceptor;
import com.example.assistant_service.security.AssistantPrincipal;
import com.example.assistant_service.service.AssistantOrchestrator;
import com.example.assistant_service.service.AssistantOrchestrator.SessionPageResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/assistant")
public class AssistantController {

	private final AssistantOrchestrator orchestrator;

	public AssistantController(AssistantOrchestrator orchestrator) {
		this.orchestrator = orchestrator;
	}

	@PostMapping("/chat")
	public ResponseEntity<ApiResponse<ChatResponse>> chat(
			@Valid @RequestBody ChatRequest request,
			HttpServletRequest httpRequest) {
		AssistantPrincipal principal = (AssistantPrincipal) httpRequest.getAttribute(
				AssistantAccessInterceptor.PRINCIPAL_ATTRIBUTE);
		Object reqId = httpRequest.getAttribute(RequestIdFilter.ATTRIBUTE);
		ChatResponse response = orchestrator.chat(principal, request, reqId == null ? null : reqId.toString());
		return ResponseEntity.ok(ApiResponse.of(response));
	}

	@GetMapping("/sessions")
	public ResponseEntity<ApiResponse<List<SessionSummaryResponse>>> listSessions(
			@RequestParam(defaultValue = "1") int page,
			@RequestParam(defaultValue = "20") int size,
			HttpServletRequest httpRequest) {
		AssistantPrincipal principal = (AssistantPrincipal) httpRequest.getAttribute(
				AssistantAccessInterceptor.PRINCIPAL_ATTRIBUTE);
		SessionPageResult result = orchestrator.listSessions(principal, page, size);
		return ResponseEntity.ok(ApiResponse.of(result.items(), result.meta()));
	}

	@GetMapping("/sessions/{sessionId}")
	public ResponseEntity<ApiResponse<SessionDetailResponse>> getSession(
			@PathVariable UUID sessionId,
			HttpServletRequest httpRequest) {
		AssistantPrincipal principal = (AssistantPrincipal) httpRequest.getAttribute(
				AssistantAccessInterceptor.PRINCIPAL_ATTRIBUTE);
		return ResponseEntity.ok(ApiResponse.of(orchestrator.getSession(principal, sessionId)));
	}

	@DeleteMapping("/sessions/{sessionId}")
	public ResponseEntity<Void> deleteSession(
			@PathVariable UUID sessionId,
			HttpServletRequest httpRequest) {
		AssistantPrincipal principal = (AssistantPrincipal) httpRequest.getAttribute(
				AssistantAccessInterceptor.PRINCIPAL_ATTRIBUTE);
		orchestrator.deleteSession(principal, sessionId);
		return ResponseEntity.noContent().build();
	}
}
