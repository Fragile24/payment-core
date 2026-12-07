package com.paymentcore.payment.service;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.idempotency.cache")
public record IdempotencyCacheProperties(boolean enabled, @NotNull Duration ttl, @NotBlank String keyPrefix) {

	public IdempotencyCacheProperties {
		if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
			throw new IllegalArgumentException("app.idempotency.cache.ttl must be positive");
		}
	}

}
