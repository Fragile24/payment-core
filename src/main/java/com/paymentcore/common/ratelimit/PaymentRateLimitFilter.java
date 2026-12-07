package com.paymentcore.common.ratelimit;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Decision;
import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Outcome;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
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

/**
 * Enforces Redis-backed token-bucket rate limiting on {@code /api/v1/payments/**}.
 */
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
		String path = request.getRequestURI();
		String contextPath = request.getContextPath();
		if (contextPath != null && !contextPath.isEmpty() && !"/".equals(contextPath) && path != null
				&& (path.equals(contextPath) || path.startsWith(contextPath + "/"))) {
			path = path.substring(contextPath.length());
		}
		return path == null || (!PAYMENTS_PATH.equals(path) && !path.startsWith(PAYMENTS_PREFIX));
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		Decision decision = rateLimiter.tryConsume(resolveClientKey(request));

		if (decision.outcome() == Outcome.ALLOWED || decision.outcome() == Outcome.REJECTED) {
			response.setHeader(LIMIT_HEADER, Long.toString(decision.limit()));
			response.setHeader(REMAINING_HEADER, Long.toString(decision.remaining()));
		}

		if (decision.outcome().permitsRequest()) {
			filterChain.doFilter(request, response);
			return;
		}

		if (decision.outcome() == Outcome.REJECTED) {
			response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
			ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED",
					"Rate limit exceeded",
					"Too many payment requests. Retry after " + decision.retryAfterSeconds() + " seconds.", request);
			problem.setProperty("limit", decision.limit());
			problem.setProperty("retryAfterSeconds", decision.retryAfterSeconds());
			writeProblem(response, HttpStatus.TOO_MANY_REQUESTS, problem);
			return;
		}

		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.SERVICE_UNAVAILABLE, "RATE_LIMITER_UNAVAILABLE",
				"Rate limiter unavailable", "Rate limiting backend is temporarily unavailable and policy is FAIL_CLOSED.",
				request);
		writeProblem(response, HttpStatus.SERVICE_UNAVAILABLE, problem);
	}

	private void writeProblem(HttpServletResponse response, HttpStatus status, ProblemDetail problem)
			throws IOException {
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write(jsonMapper.writeValueAsString(problem));
	}

	static String resolveClientKey(HttpServletRequest request) {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication != null && authentication.isAuthenticated()
				&& !(authentication instanceof AnonymousAuthenticationToken) && authentication.getName() != null
				&& !authentication.getName().isBlank()) {
			return "principal:" + authentication.getName();
		}
		String remoteAddr = request.getRemoteAddr();
		return "ip:" + (remoteAddr != null && !remoteAddr.isBlank() ? remoteAddr : "unknown");
	}

	@Configuration
	@ConditionalOnProperty(name = "app.rate-limit.enabled", havingValue = "true", matchIfMissing = true)
	static class RateLimitWiring {

		@Bean
		RedisTokenBucketRateLimiter redisTokenBucketRateLimiter(StringRedisTemplate redis,
				RateLimitProperties properties, MeterRegistry meterRegistry) {
			return new RedisTokenBucketRateLimiter(redis, properties, meterRegistry);
		}

		@Bean
		FilterRegistrationBean<PaymentRateLimitFilter> paymentRateLimitFilter(RedisTokenBucketRateLimiter rateLimiter,
				JsonMapper jsonMapper) {
			FilterRegistrationBean<PaymentRateLimitFilter> registration = new FilterRegistrationBean<>(
					new PaymentRateLimitFilter(rateLimiter, jsonMapper));
			registration.setOrder(Ordered.LOWEST_PRECEDENCE - 10);
			return registration;
		}

	}

}
