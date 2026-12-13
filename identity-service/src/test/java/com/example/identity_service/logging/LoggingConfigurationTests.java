package com.example.identity_service.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

class LoggingConfigurationTests {

	@Test
	void auditUsesMatchedTemplateAndDoesNotAttachExceptionText() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(RequestAuditFilter.LOGGER);
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender = new ListAppender<>();
		appender.setContext(context);
		appender.start();
		logger.addAppender(appender);
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/private-sentinel");
		request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/users/{id}");
		request.addHeader("X-Request-Id", "audit-test-1");
		try {
			assertThatThrownBy(() -> new RequestAuditFilter().doFilter(request, new MockHttpServletResponse(),
					(req, res) -> { throw new ServletException("exception-private-sentinel"); }))
					.isInstanceOf(ServletException.class);
			var event = appender.list.getFirst();
			assertThat(event.getFormattedMessage()).contains("/api/v1/users/{id}")
					.doesNotContain("private-sentinel");
			assertThat(event.getKeyValuePairs()).extracting(pair -> pair.key + "=" + pair.value)
					.contains("path=/api/v1/users/{id}", "exceptionType=ServletException");
			assertThat(event.getThrowableProxy()).isNull();
			assertThat(event.getMDCPropertyMap()).containsEntry("requestId", "audit-test-1");
		}
		finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}
}
