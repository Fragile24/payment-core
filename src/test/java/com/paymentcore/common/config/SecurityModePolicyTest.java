package com.paymentcore.common.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityModePolicyTest {

	@Test
	void refusesOpenModeInProduction() {
		assertThatThrownBy(() -> SecurityConfiguration.validateMode(SecurityProperties.Mode.OPEN, true))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("prod profile");
	}

	@Test
	void allowsOpenModeOutsideProduction() {
		assertThatCode(() -> SecurityConfiguration.validateMode(SecurityProperties.Mode.OPEN, false))
			.doesNotThrowAnyException();
	}

	@Test
	void allowsJwtModeInProduction() {
		assertThatCode(() -> SecurityConfiguration.validateMode(SecurityProperties.Mode.JWT, true))
			.doesNotThrowAnyException();
	}

}
