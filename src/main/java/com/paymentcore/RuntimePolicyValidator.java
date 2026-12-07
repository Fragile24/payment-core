package com.paymentcore;

import com.paymentcore.payment.service.IdempotencyCacheProperties;
import com.paymentcore.retention.RetentionProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class RuntimePolicyValidator {

	private static final String OUTBOX_ENABLED_PROPERTY = "app.outbox.enabled";

	private static final String PUBLISHER_CONFIRM_TYPE_PROPERTY = "spring.rabbitmq.publisher-confirm-type";

	private static final String PUBLISHER_RETURNS_PROPERTY = "spring.rabbitmq.publisher-returns";

	private static final String TEMPLATE_MANDATORY_PROPERTY = "spring.rabbitmq.template.mandatory";

	private static final String CORRELATED_CONFIRM_TYPE = "correlated";

	public RuntimePolicyValidator(IdempotencyCacheProperties idempotencyCacheProperties,
			RetentionProperties retentionProperties, Environment environment) {
		validateIdempotencyTtlPolicy(idempotencyCacheProperties, retentionProperties);
		validateOutboxConfirmPolicy(environment);
	}

	public static void validateIdempotencyTtlPolicy(IdempotencyCacheProperties cacheProperties,
			RetentionProperties retentionProperties) {
		if (cacheRetainsKeysLongerThanRetentionPolicy(cacheProperties, retentionProperties)) {
			throw new IllegalStateException("app.idempotency.cache.ttl (" + cacheProperties.ttl()
					+ ") must not exceed app.retention.idempotency-key-ttl (" + retentionProperties.idempotencyKeyTtl()
					+ "); otherwise Redis would retain purged idempotency keys.");
		}
	}

	public static void validateOutboxConfirmPolicy(Environment environment) {
		boolean outboxEnabled = environment.getProperty(OUTBOX_ENABLED_PROPERTY, Boolean.class, true);
		if (outboxEnabled && !hasRequiredPublisherConfirms(environment)) {
			throw new IllegalStateException(
					"Transactional outbox requires spring.rabbitmq.publisher-confirm-type=correlated, "
							+ "spring.rabbitmq.publisher-returns=true, and spring.rabbitmq.template.mandatory=true.");
		}
	}

	private static boolean cacheRetainsKeysLongerThanRetentionPolicy(IdempotencyCacheProperties cacheProperties,
			RetentionProperties retentionProperties) {
		return cacheProperties.enabled() && retentionProperties.enabled()
				&& cacheProperties.ttl().compareTo(retentionProperties.idempotencyKeyTtl()) > 0;
	}

	private static boolean hasRequiredPublisherConfirms(Environment environment) {
		String confirmType = environment.getProperty(PUBLISHER_CONFIRM_TYPE_PROPERTY, "");
		boolean publisherReturns = environment.getProperty(PUBLISHER_RETURNS_PROPERTY, Boolean.class, false);
		boolean mandatory = environment.getProperty(TEMPLATE_MANDATORY_PROPERTY, Boolean.class, false);
		return CORRELATED_CONFIRM_TYPE.equalsIgnoreCase(confirmType) && publisherReturns && mandatory;
	}

}
