package com.paymentcore.payment.service;

import com.paymentcore.common.validation.Durations;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.idempotency.cache")
public record IdempotencyCacheProperties(boolean enabled, @NotNull Duration ttl, @NotBlank String keyPrefix) {

	public IdempotencyCacheProperties {
		Durations.requirePositive(ttl, "app.idempotency.cache.ttl");
	}

}
