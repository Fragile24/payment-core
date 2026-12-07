package com.paymentcore.payment.outbox;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Outbox delivery settings. {@code app.outbox.enabled} and
 * {@code app.outbox.poll-interval-ms} are read by {@link OutboxScheduler}
 * directly, so they are not bound here.
 */
@Validated
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxProperties(@Min(1) int maxAttempts, @NotNull Duration retryDelay,
		@NotNull Duration confirmTimeout, @Min(0) long failedHealthThreshold) {

	public OutboxProperties {
		if (retryDelay != null && retryDelay.isNegative()) {
			throw new IllegalArgumentException("app.outbox.retry-delay must not be negative");
		}
		if (confirmTimeout != null && confirmTimeout.toMillis() < 1) {
			throw new IllegalArgumentException("app.outbox.confirm-timeout must be at least 1ms");
		}
	}

}
