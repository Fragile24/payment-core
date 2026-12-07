package com.paymentcore.common.ratelimit;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(boolean enabled, @Min(1) int capacity, @Min(1) int refillTokens,
		@NotNull Duration refillPeriod, @NotNull FailureMode failureMode, @NotBlank String keyPrefix) {

	public RateLimitProperties {
		if (refillPeriod != null && (refillPeriod.isZero() || refillPeriod.isNegative())) {
			throw new IllegalArgumentException("app.rate-limit.refill-period must be positive");
		}
	}

	public enum FailureMode {

		FAIL_OPEN, FAIL_CLOSED

	}

}
