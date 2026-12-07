package com.paymentcore;

import com.paymentcore.payment.service.IdempotencyCacheProperties;
import com.paymentcore.retention.RetentionProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Fail-fast startup checks for cross-module operational invariants that cannot
 * be expressed on a single {@code @ConfigurationProperties} record.
 */
@Component
public class RuntimePolicyValidator {

	public RuntimePolicyValidator(IdempotencyCacheProperties idempotencyCacheProperties,
			RetentionProperties retentionProperties, Environment environment) {
		validateIdempotencyTtlPolicy(idempotencyCacheProperties, retentionProperties);
		validateOutboxConfirmPolicy(environment);
	}

	public static void validateIdempotencyTtlPolicy(IdempotencyCacheProperties cacheProperties,
			RetentionProperties retentionProperties) {
		if (cacheProperties.enabled() && retentionProperties.enabled()
				&& cacheProperties.ttl().compareTo(retentionProperties.idempotencyKeyTtl()) > 0) {
			throw new IllegalStateException("app.idempotency.cache.ttl (" + cacheProperties.ttl()
					+ ") must not exceed app.retention.idempotency-key-ttl (" + retentionProperties.idempotencyKeyTtl()
					+ "); otherwise Redis would retain purged idempotency keys.");
		}
	}

	public static void validateOutboxConfirmPolicy(Environment environment) {
		boolean outboxEnabled = environment.getProperty("app.outbox.enabled", Boolean.class, true);
		if (!outboxEnabled) {
			return;
		}
		String confirmType = environment.getProperty("spring.rabbitmq.publisher-confirm-type", "");
		boolean publisherReturns = environment.getProperty("spring.rabbitmq.publisher-returns", Boolean.class, false);
		boolean mandatory = environment.getProperty("spring.rabbitmq.template.mandatory", Boolean.class, false);
		if (!"correlated".equalsIgnoreCase(confirmType) || !publisherReturns || !mandatory) {
			throw new IllegalStateException("Transactional outbox requires spring.rabbitmq.publisher-confirm-type=correlated, "
					+ "spring.rabbitmq.publisher-returns=true, and spring.rabbitmq.template.mandatory=true.");
		}
	}

}
