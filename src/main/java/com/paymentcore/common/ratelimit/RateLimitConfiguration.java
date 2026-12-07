package com.paymentcore.common.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@ConditionalOnProperty(name = "app.rate-limit.enabled", havingValue = "true", matchIfMissing = true)
class RateLimitConfiguration {

	private static final int FILTER_ORDER = Ordered.LOWEST_PRECEDENCE - 10;

	@Bean
	RedisTokenBucketRateLimiter redisTokenBucketRateLimiter(StringRedisTemplate redis, RateLimitProperties properties,
			MeterRegistry meterRegistry) {
		return new RedisTokenBucketRateLimiter(redis, properties, meterRegistry);
	}

	@Bean
	FilterRegistrationBean<PaymentRateLimitFilter> paymentRateLimitFilter(RedisTokenBucketRateLimiter rateLimiter,
			JsonMapper jsonMapper) {
		FilterRegistrationBean<PaymentRateLimitFilter> registration = new FilterRegistrationBean<>(
				new PaymentRateLimitFilter(rateLimiter, jsonMapper));
		registration.setOrder(FILTER_ORDER);
		return registration;
	}

}
