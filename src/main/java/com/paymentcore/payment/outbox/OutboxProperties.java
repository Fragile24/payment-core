package com.paymentcore.payment.outbox;

import com.paymentcore.common.validation.Durations;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxProperties(@Min(1) int maxAttempts, @NotNull Duration retryDelay, @NotNull Duration confirmTimeout,
		@Min(0) long failedHealthThreshold) {

	public OutboxProperties {
		Durations.requireNonNegative(retryDelay, "app.outbox.retry-delay");
		Durations.requireAtLeastOneMillis(confirmTimeout, "app.outbox.confirm-timeout");
	}

}
