package com.paymentcore.common.validation;

import java.time.Duration;

public final class Durations {

	private Durations() {
	}

	public static void requireAtLeastOneMillis(Duration value, String name) {
		if (value != null && value.toMillis() < 1) {
			throw new IllegalArgumentException(name + " must be at least 1ms");
		}
	}

	public static void requireNonNullAtLeastOneMillis(Duration value, String name) {
		if (value == null || value.toMillis() < 1) {
			throw new IllegalArgumentException(name + " must be at least 1ms");
		}
	}

	public static void requirePositive(Duration value, String name) {
		if (value != null && (value.isZero() || value.isNegative())) {
			throw new IllegalArgumentException(name + " must be positive");
		}
	}

	public static void requireNonNegative(Duration value, String name) {
		if (value != null && value.isNegative()) {
			throw new IllegalArgumentException(name + " must not be negative");
		}
	}

}
