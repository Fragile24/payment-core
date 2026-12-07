package com.paymentcore;

import com.paymentcore.payment.service.IdempotencyCacheProperties;
import com.paymentcore.retention.RetentionProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimePolicyValidatorTest {

	@Test
	void rejectsRedisIdempotencyTtlLongerThanRetentionTtlWhenBothEnabled() {
		IdempotencyCacheProperties cache = new IdempotencyCacheProperties(true, Duration.ofDays(10), "idem:");
		RetentionProperties retention = retentionProps(true, Duration.ofDays(7));

		assertThatThrownBy(() -> RuntimePolicyValidator.validateIdempotencyTtlPolicy(cache, retention))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("app.idempotency.cache.ttl");
	}

	@Test
	void allowsRedisIdempotencyTtlLessThanOrEqualToRetentionTtlOrWhenDisabled() {
		RetentionProperties retention = retentionProps(true, Duration.ofDays(7));
		assertThatCode(() -> RuntimePolicyValidator
			.validateIdempotencyTtlPolicy(new IdempotencyCacheProperties(true, Duration.ofDays(7), "idem:"), retention))
			.doesNotThrowAnyException();
		assertThatCode(() -> RuntimePolicyValidator
			.validateIdempotencyTtlPolicy(new IdempotencyCacheProperties(false, Duration.ofDays(30), "idem:"), retention))
			.doesNotThrowAnyException();
		assertThatCode(() -> RuntimePolicyValidator.validateIdempotencyTtlPolicy(
				new IdempotencyCacheProperties(true, Duration.ofDays(30), "idem:"),
				retentionProps(false, Duration.ofDays(7))))
			.doesNotThrowAnyException();
	}

	@Test
	void rejectsMissingBrokerConfirmOrMandatorySettingsWhenOutboxEnabled() {
		MockEnvironment missingConfirm = new MockEnvironment().withProperty("app.outbox.enabled", "true")
			.withProperty("spring.rabbitmq.publisher-returns", "true")
			.withProperty("spring.rabbitmq.template.mandatory", "true");
		assertThatThrownBy(() -> RuntimePolicyValidator.validateOutboxConfirmPolicy(missingConfirm))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("publisher-confirm-type=correlated");

		MockEnvironment missingReturns = new MockEnvironment().withProperty("app.outbox.enabled", "true")
			.withProperty("spring.rabbitmq.publisher-confirm-type", "correlated")
			.withProperty("spring.rabbitmq.publisher-returns", "false")
			.withProperty("spring.rabbitmq.template.mandatory", "true");
		assertThatThrownBy(() -> RuntimePolicyValidator.validateOutboxConfirmPolicy(missingReturns))
			.isInstanceOf(IllegalStateException.class);

		MockEnvironment missingMandatory = new MockEnvironment().withProperty("app.outbox.enabled", "true")
			.withProperty("spring.rabbitmq.publisher-confirm-type", "correlated")
			.withProperty("spring.rabbitmq.publisher-returns", "true")
			.withProperty("spring.rabbitmq.template.mandatory", "false");
		assertThatThrownBy(() -> RuntimePolicyValidator.validateOutboxConfirmPolicy(missingMandatory))
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void allowsValidOutboxConfirmPolicyOrDisabledOutbox() {
		MockEnvironment valid = new MockEnvironment().withProperty("app.outbox.enabled", "true")
			.withProperty("spring.rabbitmq.publisher-confirm-type", "correlated")
			.withProperty("spring.rabbitmq.publisher-returns", "true")
			.withProperty("spring.rabbitmq.template.mandatory", "true");
		assertThatCode(() -> RuntimePolicyValidator.validateOutboxConfirmPolicy(valid)).doesNotThrowAnyException();

		MockEnvironment disabled = new MockEnvironment().withProperty("app.outbox.enabled", "false");
		assertThatCode(() -> RuntimePolicyValidator.validateOutboxConfirmPolicy(disabled)).doesNotThrowAnyException();
	}

	private RetentionProperties retentionProps(boolean enabled, Duration idempotencyKeyTtl) {
		return new RetentionProperties(enabled, 3600000L, 60000L, 100, 10, idempotencyKeyTtl, Duration.ofDays(30),
				Duration.ofDays(14), Duration.ofMinutes(10), false);
	}

}
