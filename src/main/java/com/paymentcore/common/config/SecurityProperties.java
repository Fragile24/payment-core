package com.paymentcore.common.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.security")
public record SecurityProperties(@NotNull Mode mode, @NotBlank String opsScope) {

	public enum Mode {

		OPEN, JWT

	}

}
