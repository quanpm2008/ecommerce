package com.example.notification_service.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Request audit log with bounded MVC route templates, never raw request paths, query strings, headers or bodies.
 * Health and Eureka traffic is skipped. The request ID is taken from X-Request-Id and is never invented here.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestAuditFilter extends OncePerRequestFilter {

	static final String LOGGER = "audit.request";

	private static final Logger log = LoggerFactory.getLogger(LOGGER);

	private static final String MDC_KEY = "requestId";

	private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI();
		return path.startsWith("/actuator") || path.startsWith("/eureka");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		boolean ownsMdc = false;
		String header = request.getHeader("X-Request-Id");
		if (MDC.get(MDC_KEY) == null && header != null && SAFE_ID.matcher(header).matches()) {
			MDC.put(MDC_KEY, header);
			ownsMdc = true;
		}
		long start = System.nanoTime();
		Throwable failure = null;
		try {
			chain.doFilter(request, response);
		}
		catch (ServletException | IOException | RuntimeException e) {
			failure = e;
			throw e;
		}
		finally {
			int status = failure != null ? 500 : response.getStatus();
			long millis = (System.nanoTime() - start) / 1_000_000;
			Level level = status >= 500 ? Level.ERROR : status >= 400 ? Level.WARN : Level.INFO;
			Object matchedPattern = request.getAttribute(
					org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
			String path = matchedPattern instanceof String pattern ? pattern : "<unmatched>";
			log.atLevel(level)
				.addKeyValue("method", request.getMethod())
				.addKeyValue("path", path)
				.addKeyValue("status", status)
				.addKeyValue("durationMs", millis)
				.addKeyValue("client", request.getRemoteAddr())
				.addKeyValue("exceptionType", failure == null ? null : failure.getClass().getSimpleName())
				.log("{} {} {} {}ms", request.getMethod(), path, status, millis);
			if (ownsMdc) {
				MDC.remove(MDC_KEY);
			}
		}
	}

}
