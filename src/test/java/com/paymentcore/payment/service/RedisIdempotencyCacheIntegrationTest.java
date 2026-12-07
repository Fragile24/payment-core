package com.paymentcore.payment.service;

import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.service.PaymentService.CreationOutcome;
import com.paymentcore.payment.service.PaymentService.CreationResult;
import com.paymentcore.payment.service.PaymentService.IdempotencyConflictException;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.retention.enabled=false",
		"app.idempotency.cache.enabled=true", "app.idempotency.cache.key-prefix=test:idem:" })
@Import(TestcontainersConfiguration.class)
class RedisIdempotencyCacheIntegrationTest {

	@Autowired
	private PaymentService paymentService;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private MeterRegistry meterRegistry;

	@BeforeEach
	void cleanState() {
		Set<String> keys = redis.keys("test:idem:*");
		if (keys != null && !keys.isEmpty()) {
			redis.delete(keys);
		}
		jdbc.update("DELETE FROM payment_audit_logs");
		jdbc.update("DELETE FROM idempotency_keys");
		jdbc.update("DELETE FROM outbox_events");
		jdbc.update("DELETE FROM payments");
	}

	@Test
	void servesHotReplaysAndDetectsConflictsFromRedisBeforeDatabase() {
		String key = "hot-cache-0001";
		CreatePaymentRequest request = new CreatePaymentRequest(new BigDecimal("42.50"), "USD", "ORDER-HOT-1",
				"Hot cache test");

		CreationResult created = paymentService.create(key, request);
		assertThat(created.outcome()).isEqualTo(CreationOutcome.CREATED);
		assertThat(redis.hasKey("test:idem:" + key)).isTrue();

		jdbc.update("DELETE FROM idempotency_keys WHERE idempotency_key = ?", key);

		CreationResult replayed = paymentService.create(key,
				new CreatePaymentRequest(new BigDecimal("42.5"), "usd", " ORDER-HOT-1 ", " Hot cache test "));
		assertThat(replayed.outcome()).isEqualTo(CreationOutcome.REPLAYED);
		assertThat(replayed.payment().id()).isEqualTo(created.payment().id());
		assertThat(meterRegistry.get("payment.idempotency.cache").tag("outcome", "hit").counter().count())
			.isGreaterThanOrEqualTo(1);

		CreatePaymentRequest conflicting = new CreatePaymentRequest(new BigDecimal("99.99"), "USD", "ORDER-HOT-1",
				"Hot cache test");
		assertThatThrownBy(() -> paymentService.create(key, conflicting))
			.isInstanceOf(IdempotencyConflictException.class);
		assertThat(meterRegistry.get("payment.idempotency.cache").tag("outcome", "conflict").counter().count())
			.isGreaterThanOrEqualTo(1);
	}

	@Test
	void fallsThroughToDatabaseOnCacheMissAndRepopulatesRedis() {
		String key = "hot-cache-miss-0001";
		CreatePaymentRequest request = new CreatePaymentRequest(new BigDecimal("19.00"), "EUR", "ORDER-HOT-2",
				"Cache miss fallback");

		CreationResult created = paymentService.create(key, request);
		redis.delete("test:idem:" + key);
		assertThat(redis.hasKey("test:idem:" + key)).isFalse();

		CreationResult replayed = paymentService.create(key, request);
		assertThat(replayed.outcome()).isEqualTo(CreationOutcome.REPLAYED);
		assertThat(replayed.payment().id()).isEqualTo(created.payment().id());
		assertThat(redis.hasKey("test:idem:" + key)).isTrue();
		assertThat(meterRegistry.get("payment.idempotency.cache").tag("outcome", "miss").counter().count())
			.isGreaterThanOrEqualTo(2);
	}

}
