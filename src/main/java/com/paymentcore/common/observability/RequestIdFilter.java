package com.paymentcore.common.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestIdFilter extends OncePerRequestFilter {

	public static final String HEADER_NAME = "X-Request-Id";

	public static final String MDC_KEY = "requestId";

	private static final Pattern LOG_SAFE_REQUEST_ID_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		String requestId = resolveRequestId(request.getHeader(HEADER_NAME));
		bindRequestId(response, requestId);
		try {
			filterChain.doFilter(request, response);
		}
		finally {
			clearRequestIdFromThreadMdc();
		}
	}

	public static String resolveRequestId(String incomingId) {
		return isLogSafeRequestId(incomingId) ? incomingId : UUID.randomUUID().toString();
	}

	private static boolean isLogSafeRequestId(String candidate) {
		return candidate != null && LOG_SAFE_REQUEST_ID_PATTERN.matcher(candidate).matches();
	}

	private static void bindRequestId(HttpServletResponse response, String requestId) {
		MDC.put(MDC_KEY, requestId);
		response.setHeader(HEADER_NAME, requestId);
	}

	private static void clearRequestIdFromThreadMdc() {
		MDC.remove(MDC_KEY);
	}

}
