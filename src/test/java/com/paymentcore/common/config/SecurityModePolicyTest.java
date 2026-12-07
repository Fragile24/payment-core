package com.paymentcore.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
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

	@Test
	void detectsCommonProductionProfileNamingConventions() {
		for (String profile : new String[] { "prod", "production", "live", "prod-eu", "prod_us", "eu-prod", "us_prod",
				"PROD" }) {
			MockEnvironment env = new MockEnvironment().withProperty("spring.profiles.active", profile);
			env.setActiveProfiles(profile);
			assertThat(SecurityConfiguration.isProductionProfile(env)).as("profile=%s", profile).isTrue();
		}

		for (String profile : new String[] { "local", "dev", "test", "staging", "product" }) {
			MockEnvironment env = new MockEnvironment();
			env.setActiveProfiles(profile);
			assertThat(SecurityConfiguration.isProductionProfile(env)).as("profile=%s", profile).isFalse();
		}
	}

}
