package com.paymentcore.common.ratelimit;

import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.common.observability.RequestIdFilter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.retention.enabled=false",
		"app.rate-limit.enabled=true", "app.rate-limit.capacity=3", "app.rate-limit.refill-tokens=3",
		"app.rate-limit.refill-period=60s", "app.rate-limit.failure-mode=FAIL_CLOSED",
		"app.rate-limit.key-prefix=test:ratelimit:" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PaymentRateLimitIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private MeterRegistry meterRegistry;

	@BeforeEach
	void clearRateLimitKeys() {
		Set<String> keys = redis.keys("test:ratelimit:*");
		if (keys != null && !keys.isEmpty()) {
			redis.delete(keys);
		}
	}

	@Test
	void enforcesTokenBucketReturnsProblemDetails429AndSkipsOpsEndpoints() throws Exception {
		exhaustPaymentRateLimitBucket();
		assertThrottledPaymentReturnsProblemDetails();
		assertOperationalAndActuatorEndpointsRemainReachable();
		assertRateLimitMetricsRecorded();
	}

	private void exhaustPaymentRateLimitBucket() throws Exception {
		for (int remaining = 2; remaining >= 0; remaining--) {
			mockMvc.perform(get("/api/v1/payments"))
				.andExpect(status().isOk())
				.andExpect(header().string(PaymentRateLimitFilter.LIMIT_HEADER, "3"))
				.andExpect(header().string(PaymentRateLimitFilter.REMAINING_HEADER, String.valueOf(remaining)));
		}
	}

	private void assertThrottledPaymentReturnsProblemDetails() throws Exception {
		mockMvc.perform(get("/api/v1/payments").header(RequestIdFilter.HEADER_NAME, "rl-corr-0001"))
			.andExpect(status().isTooManyRequests())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(header().string(PaymentRateLimitFilter.LIMIT_HEADER, "3"))
			.andExpect(header().string(PaymentRateLimitFilter.REMAINING_HEADER, "0"))
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER))
			.andExpect(header().string(RequestIdFilter.HEADER_NAME, "rl-corr-0001"))
			.andExpect(jsonPath("$.status").value(429))
			.andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
			.andExpect(jsonPath("$.limit").value(3))
			.andExpect(jsonPath("$.retryAfterSeconds").isNumber())
			.andExpect(jsonPath("$.requestId").value("rl-corr-0001"));
	}

	private void assertOperationalAndActuatorEndpointsRemainReachable() throws Exception {
		mockMvc.perform(get("/api/v1/ops/outbox")).andExpect(status().isOk());
		mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
	}

	private void assertRateLimitMetricsRecorded() {
		assertThat(meterRegistry.get("rate.limit.requests").tag("outcome", "allowed").counter().count())
			.isGreaterThanOrEqualTo(3);
		assertThat(meterRegistry.get("rate.limit.requests").tag("outcome", "rejected").counter().count())
			.isGreaterThanOrEqualTo(1);
	}

}
