package com.paymentcore.common.ratelimit;

import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Decision;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PaymentRateLimitFilterTest {

	private final RedisTokenBucketRateLimiter rateLimiter = mock(RedisTokenBucketRateLimiter.class);

	private final PaymentRateLimitFilter filter = new PaymentRateLimitFilter(rateLimiter, JsonMapper.builder().build());

	@AfterEach
	void clearSecurityContext() {
		SecurityContextHolder.clearContext();
	}

	@Test
	void skipsNonPaymentEndpoints() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/ops/outbox");
		MockHttpServletResponse response = new MockHttpServletResponse();
		FilterChain chain = mock(FilterChain.class);

		filter.doFilter(request, response, chain);

		verify(chain).doFilter(request, response);
		verifyNoInteractions(rateLimiter);
	}

	@Test
	void enforcesRateLimitWhenDeployedUnderNonEmptyContextPath() throws Exception {
		when(rateLimiter.tryConsume("ip:10.0.0.5")).thenReturn(Decision.rejected(10, 3));

		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay/api/v1/payments");
		request.setContextPath("/pay");
		request.setRemoteAddr("10.0.0.5");
		MockHttpServletResponse response = new MockHttpServletResponse();
		FilterChain chain = mock(FilterChain.class);

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(429);
		verify(rateLimiter).tryConsume("ip:10.0.0.5");
		verifyNoInteractions(chain);
	}

	@Test
	void returnsServiceUnavailableProblemWhenFailClosed() throws Exception {
		when(rateLimiter.tryConsume("ip:10.0.0.1")).thenReturn(Decision.failClosed(10));

		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/payments");
		request.setRemoteAddr("10.0.0.1");
		MockHttpServletResponse response = new MockHttpServletResponse();
		FilterChain chain = mock(FilterChain.class);

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(503);
		assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(response.getContentAsString()).contains("RATE_LIMITER_UNAVAILABLE");
		verifyNoInteractions(chain);
	}

	@Test
	void allowsRequestWhenFailOpen() throws Exception {
		when(rateLimiter.tryConsume("ip:10.0.0.2")).thenReturn(Decision.failOpen(10));

		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/payments");
		request.setRemoteAddr("10.0.0.2");
		MockHttpServletResponse response = new MockHttpServletResponse();
		FilterChain chain = mock(FilterChain.class);

		filter.doFilter(request, response, chain);

		verify(chain).doFilter(request, response);
	}

	@Test
	void resolvesAuthenticatedPrincipalOverIpAddress() {
		SecurityContextHolder.getContext()
			.setAuthentication(new UsernamePasswordAuthenticationToken("merchant-42", "n/a", List.of()));
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/payments");
		request.setRemoteAddr("10.0.0.99");

		assertThat(PaymentRateLimitFilter.resolveClientKey(request)).isEqualTo("principal:merchant-42");
	}

}
