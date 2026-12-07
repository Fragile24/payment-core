package com.paymentcore.common.ratelimit;

import com.paymentcore.common.ratelimit.RateLimitProperties.FailureMode;
import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Decision;
import com.paymentcore.common.ratelimit.RedisTokenBucketRateLimiter.Outcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisTokenBucketRateLimiterTest {

	@Test
	void failsOpenWhenRedisIsUnavailableAndModeIsFailOpen() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
			.thenThrow(new RedisConnectionFailureException("Redis down"));

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RateLimitProperties props = new RateLimitProperties(true, 10, 10, Duration.ofMinutes(1), FailureMode.FAIL_OPEN,
				"rl:");
		RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(redis, props, registry);

		Decision decision = limiter.tryConsume("ip:127.0.0.1");

		assertThat(decision.outcome()).isEqualTo(Outcome.FAIL_OPEN);
		assertThat(decision.outcome().permitsRequest()).isTrue();
		assertThat(registry.get("rate.limit.requests").tag("outcome", "fail_open").counter().count()).isEqualTo(1);
	}

	@Test
	void failsClosedWhenRedisIsUnavailableAndModeIsFailClosed() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
			.thenThrow(new RedisConnectionFailureException("Redis down"));

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RateLimitProperties props = new RateLimitProperties(true, 10, 10, Duration.ofMinutes(1),
				FailureMode.FAIL_CLOSED, "rl:");
		RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(redis, props, registry);

		Decision decision = limiter.tryConsume("ip:127.0.0.1");

		assertThat(decision.outcome()).isEqualTo(Outcome.FAIL_CLOSED);
		assertThat(decision.outcome().permitsRequest()).isFalse();
		assertThat(registry.get("rate.limit.requests").tag("outcome", "fail_closed").counter().count()).isEqualTo(1);
	}

	@Test
	void treatsEmptyScriptResultAsBackendFailure() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(List.of());

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RateLimitProperties props = new RateLimitProperties(true, 10, 10, Duration.ofMinutes(1),
				FailureMode.FAIL_CLOSED, "rl:");
		RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(redis, props, registry);

		Decision decision = limiter.tryConsume("ip:127.0.0.1");

		assertThat(decision.outcome()).isEqualTo(Outcome.FAIL_CLOSED);
	}

	@Test
	void rejectsSubMillisecondRefillPeriodThatWouldTruncateToZeroInLua() {
		assertThatThrownBy(() -> new RateLimitProperties(true, 10, 10, Duration.ofNanos(500_000),
				FailureMode.FAIL_CLOSED, "rl:"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("at least 1ms");
	}

}
