package com.paymentcore.common.ratelimit;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Decision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

public class PaymentRateLimitFilter extends OncePerRequestFilter {

	public static final String LIMIT_HEADER = "X-RateLimit-Limit";

	public static final String REMAINING_HEADER = "X-RateLimit-Remaining";

	private static final String PAYMENTS_PATH = "/api/v1/payments";

	private static final String PAYMENTS_PREFIX = "/api/v1/payments/";

	private final RedisTokenBucketRateLimiter rateLimiter;

	private final JsonMapper jsonMapper;

	public PaymentRateLimitFilter(RedisTokenBucketRateLimiter rateLimiter, JsonMapper jsonMapper) {
		this.rateLimiter = rateLimiter;
		this.jsonMapper = jsonMapper;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !isPaymentsEndpoint(applicationRelativePath(request));
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		Decision decision = rateLimiter.tryConsume(resolveClientKey(request));

		if (decision.outcome().reportsQuotaHeaders()) {
			writeQuotaHeaders(response, decision);
		}

		switch (decision.outcome()) {
			case ALLOWED, FAIL_OPEN -> filterChain.doFilter(request, response);
			case REJECTED -> writeRateLimitExceeded(request, response, decision);
			case FAIL_CLOSED -> writeRateLimiterUnavailable(request, response);
		}
	}

	static String resolveClientKey(HttpServletRequest request) {
		return resolveAuthenticatedPrincipalName()
			.map((principal) -> "principal:" + principal)
			.orElseGet(() -> "ip:" + resolveRemoteAddress(request));
	}

	private static String applicationRelativePath(HttpServletRequest request) {
		String path = request.getRequestURI();
		String contextPath = request.getContextPath();
		if (path == null || contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
			return path;
		}
		if (path.equals(contextPath) || path.startsWith(contextPath + "/")) {
			return path.substring(contextPath.length());
		}
		return path;
	}

	private static boolean isPaymentsEndpoint(String path) {
		return path != null && (PAYMENTS_PATH.equals(path) || path.startsWith(PAYMENTS_PREFIX));
	}

	private static Optional<String> resolveAuthenticatedPrincipalName() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		boolean isNamedUser = authentication != null && authentication.isAuthenticated()
				&& !(authentication instanceof AnonymousAuthenticationToken) && authentication.getName() != null
				&& !authentication.getName().isBlank();
		return isNamedUser ? Optional.of(authentication.getName()) : Optional.empty();
	}

	private static String resolveRemoteAddress(HttpServletRequest request) {
		String remoteAddr = request.getRemoteAddr();
		return remoteAddr != null && !remoteAddr.isBlank() ? remoteAddr : "unknown";
	}

	private void writeQuotaHeaders(HttpServletResponse response, Decision decision) {
		response.setHeader(LIMIT_HEADER, Long.toString(decision.limit()));
		response.setHeader(REMAINING_HEADER, Long.toString(decision.remaining()));
	}

	private void writeRateLimitExceeded(HttpServletRequest request, HttpServletResponse response, Decision decision)
			throws IOException {
		response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED",
				"Rate limit exceeded",
				"Too many payment requests. Retry after " + decision.retryAfterSeconds() + " seconds.", request);
		problem.setProperty("limit", decision.limit());
		problem.setProperty("retryAfterSeconds", decision.retryAfterSeconds());
		writeProblem(response, HttpStatus.TOO_MANY_REQUESTS, problem);
	}

	private void writeRateLimiterUnavailable(HttpServletRequest request, HttpServletResponse response)
			throws IOException {
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.SERVICE_UNAVAILABLE, "RATE_LIMITER_UNAVAILABLE",
				"Rate limiter unavailable",
				"Rate limiting backend is temporarily unavailable and policy is FAIL_CLOSED.", request);
		writeProblem(response, HttpStatus.SERVICE_UNAVAILABLE, problem);
	}

	private void writeProblem(HttpServletResponse response, HttpStatus status, ProblemDetail problem) throws IOException {
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write(jsonMapper.writeValueAsString(problem));
	}

}
