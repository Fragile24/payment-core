package com.paymentcore.common.validation;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurationsTest {

	@Test
	void requireAtLeastOneMillisAllowsNullAndDurationsOfAtLeastOneMillisecond() {
		assertThatCode(() -> Durations.requireAtLeastOneMillis(null, "timeout")).doesNotThrowAnyException();
		assertThatCode(() -> Durations.requireAtLeastOneMillis(Duration.ofMillis(1), "timeout"))
			.doesNotThrowAnyException();
	}

	@Test
	void requireAtLeastOneMillisRejectsSubMillisecondAndNegativeDurations() {
		assertThatThrownBy(() -> Durations.requireAtLeastOneMillis(Duration.ZERO, "timeout"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("timeout must be at least 1ms");
		assertThatThrownBy(() -> Durations.requireAtLeastOneMillis(Duration.ofNanos(500_000), "timeout"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("timeout must be at least 1ms");
		assertThatThrownBy(() -> Durations.requireAtLeastOneMillis(Duration.ofMillis(-1), "timeout"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void requireNonNullAtLeastOneMillisRejectsNullAndSubMillisecondDurations() {
		assertThatCode(() -> Durations.requireNonNullAtLeastOneMillis(Duration.ofMillis(1), "ttl"))
			.doesNotThrowAnyException();
		assertThatThrownBy(() -> Durations.requireNonNullAtLeastOneMillis(null, "ttl"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("ttl must be at least 1ms");
		assertThatThrownBy(() -> Durations.requireNonNullAtLeastOneMillis(Duration.ZERO, "ttl"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("ttl must be at least 1ms");
	}

	@Test
	void requirePositiveAllowsNullAndPositiveDurationsOnly() {
		assertThatCode(() -> Durations.requirePositive(null, "ttl")).doesNotThrowAnyException();
		assertThatCode(() -> Durations.requirePositive(Duration.ofNanos(1), "ttl")).doesNotThrowAnyException();
		assertThatThrownBy(() -> Durations.requirePositive(Duration.ZERO, "ttl"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("ttl must be positive");
		assertThatThrownBy(() -> Durations.requirePositive(Duration.ofSeconds(-1), "ttl"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("ttl must be positive");
	}

	@Test
	void requireNonNegativeAllowsNullZeroAndPositiveDurations() {
		assertThatCode(() -> Durations.requireNonNegative(null, "grace")).doesNotThrowAnyException();
		assertThatCode(() -> Durations.requireNonNegative(Duration.ZERO, "grace")).doesNotThrowAnyException();
		assertThatCode(() -> Durations.requireNonNegative(Duration.ofSeconds(5), "grace")).doesNotThrowAnyException();
		assertThatThrownBy(() -> Durations.requireNonNegative(Duration.ofMillis(-1), "grace"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("grace must not be negative");
	}

}
