package com.paymentcore.common.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Locale;
import java.util.Set;

@Configuration
@EnableWebSecurity
public class SecurityConfiguration {

	private static final Logger log = LoggerFactory.getLogger(SecurityConfiguration.class);

	private static final Set<String> PRODUCTION_PROFILE_NAMES = Set.of("prod", "production", "live");

	private static final String[] PUBLIC_ENDPOINTS = { "/actuator/health", "/actuator/health/**", "/actuator/info",
			"/actuator/prometheus", "/error", "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**" };

	private static final String OPS_ENDPOINTS = "/api/v1/ops/**";

	private static final String SCOPE_AUTHORITY_PREFIX = "SCOPE_";

	private final SecurityProperties properties;

	public SecurityConfiguration(SecurityProperties properties, Environment environment) {
		validateMode(properties.mode(), isProductionProfile(environment));
		this.properties = properties;
	}

	public static boolean isProductionProfile(Environment environment) {
		for (String rawProfile : environment.getActiveProfiles()) {
			if (isProductionProfileName(rawProfile)) {
				return true;
			}
		}
		return false;
	}

	public static void validateMode(SecurityProperties.Mode mode, boolean productionProfile) {
		if (productionProfile && mode == SecurityProperties.Mode.OPEN) {
			throw new IllegalStateException(
					"app.security.mode=OPEN is not allowed with the prod profile. Configure JWT/OpenID Connect.");
		}
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
		http.csrf(AbstractHttpConfigurer::disable)
			.sessionManagement((session) -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

		switch (properties.mode()) {
			case JWT -> configureJwtSecurity(http);
			case OPEN -> configureOpenSecurity(http);
		}

		return http.build();
	}

	private void configureJwtSecurity(HttpSecurity http) throws Exception {
		http.oauth2ResourceServer((oauth2) -> oauth2.jwt(Customizer.withDefaults()))
			.authorizeHttpRequests((requests) -> requests.requestMatchers(PUBLIC_ENDPOINTS)
				.permitAll()
				.requestMatchers(OPS_ENDPOINTS)
				.hasAuthority(SCOPE_AUTHORITY_PREFIX + properties.opsScope())
				.anyRequest()
				.authenticated());
	}

	private void configureOpenSecurity(HttpSecurity http) throws Exception {
		log.warn("Security mode is OPEN: payment endpoints are accessible without authentication.");
		http.authorizeHttpRequests((requests) -> requests.requestMatchers(PUBLIC_ENDPOINTS)
			.permitAll()
			.anyRequest()
			.permitAll());
	}

	private static boolean isProductionProfileName(String rawProfile) {
		if (rawProfile == null) {
			return false;
		}
		String normalized = rawProfile.trim().toLowerCase(Locale.ROOT);
		return PRODUCTION_PROFILE_NAMES.contains(normalized) || normalized.startsWith("prod-")
				|| normalized.startsWith("prod_") || normalized.endsWith("-prod") || normalized.endsWith("_prod");
	}

}
