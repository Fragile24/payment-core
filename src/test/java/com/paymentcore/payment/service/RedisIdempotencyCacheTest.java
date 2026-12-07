package com.paymentcore.payment.service;

import com.paymentcore.payment.domain.PaymentStatus;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.dto.PaymentResponse;
import com.paymentcore.payment.service.PaymentRequestNormalizer.Normalized;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisIdempotencyCacheTest {

	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	@Test
	void degradesGracefullyWhenRedisLookupAndWriteFail() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOps = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(valueOps);
		when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));
		doThrow(new RedisConnectionFailureException("Redis down")).when(valueOps).set(anyString(), anyString(),
				any(Duration.class));

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RedisIdempotencyCache cache = new RedisIdempotencyCache(providerOf(redis),
				new IdempotencyCacheProperties(true, Duration.ofMinutes(15), "idem:"), jsonMapper,
				new PaymentMetrics(registry));

		Normalized request = PaymentRequestNormalizer.normalize("cache-err-0001",
				new CreatePaymentRequest(new BigDecimal("10.00"), "USD", "REF-1", "Desc"));

		assertThat(cache.lookup(request)).isEmpty();
		cache.put(request, sampleResponse());

		assertThat(registry.get("payment.idempotency.cache").tag("outcome", "error").counter().count()).isEqualTo(2);
	}

	@Test
	void fallsBackWhenCachedEntryIsCorrupted() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOps = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(valueOps);
		when(valueOps.get("idem:cache-corrupt-0001")).thenReturn("{not-valid-json");

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RedisIdempotencyCache cache = new RedisIdempotencyCache(providerOf(redis),
				new IdempotencyCacheProperties(true, Duration.ofMinutes(15), "idem:"), jsonMapper,
				new PaymentMetrics(registry));

		Normalized request = PaymentRequestNormalizer.normalize("cache-corrupt-0001",
				new CreatePaymentRequest(new BigDecimal("10.00"), "USD", "REF-1", "Desc"));

		assertThat(cache.lookup(request)).isEmpty();
		assertThat(registry.get("payment.idempotency.cache").tag("outcome", "error").counter().count()).isEqualTo(1);
	}

	@Test
	void bypassesRedisWhenDisabled() {
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		RedisIdempotencyCache cache = new RedisIdempotencyCache(providerOf(null),
				new IdempotencyCacheProperties(false, Duration.ofMinutes(15), "idem:"), jsonMapper,
				new PaymentMetrics(registry));

		Normalized request = PaymentRequestNormalizer.normalize("cache-disabled-0001",
				new CreatePaymentRequest(new BigDecimal("10.00"), "USD", "REF-1", "Desc"));

		assertThat(cache.lookup(request)).isEmpty();
		cache.put(request, sampleResponse());
		assertThat(registry.find("payment.idempotency.cache").counter()).isNull();
	}

	@SuppressWarnings("unchecked")
	private static ObjectProvider<StringRedisTemplate> providerOf(StringRedisTemplate template) {
		ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(template);
		return provider;
	}

	private static PaymentResponse sampleResponse() {
		Instant now = Instant.now();
		return new PaymentResponse(UUID.randomUUID(), PaymentStatus.INITIATED, new BigDecimal("10.00"), "USD", "REF-1",
				"Desc", 0L, now, now, null, null, null, null, null);
	}

}
