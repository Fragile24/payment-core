package com.paymentcore.ledger;

import com.paymentcore.common.api.InvalidQueryParameterException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

public record PaymentProjectionFilter(String status, String currency, BigDecimal minAmount, BigDecimal maxAmount,
		Instant updatedAfter, Instant updatedBefore) {

	private static final Pattern STATUS_PATTERN = Pattern.compile("[A-Z_]{1,32}");

	private static final Pattern CURRENCY_PATTERN = Pattern.compile("[A-Z]{3}");

	public static PaymentProjectionFilter of(String status, String currency, BigDecimal minAmount,
			BigDecimal maxAmount, Instant updatedAfter, Instant updatedBefore) {
		return new PaymentProjectionFilter(status, currency, minAmount, maxAmount, updatedAfter, updatedBefore)
			.normalized();
	}

	public PaymentProjectionFilter normalized() {
		String normalizedStatus = trimToNull(status);
		if (normalizedStatus != null) {
			normalizedStatus = normalizedStatus.toUpperCase(Locale.ROOT);
			if (!STATUS_PATTERN.matcher(normalizedStatus).matches()) {
				throw new InvalidQueryParameterException("status",
						"Status filter must match [A-Z_]{1,32}.");
			}
		}

		String normalizedCurrency = trimToNull(currency);
		if (normalizedCurrency != null) {
			normalizedCurrency = normalizedCurrency.toUpperCase(Locale.ROOT);
			if (!CURRENCY_PATTERN.matcher(normalizedCurrency).matches()) {
				throw new InvalidQueryParameterException("currency",
						"Currency filter must be a 3-letter ISO-4217 code.");
			}
		}

		if (minAmount != null && minAmount.compareTo(BigDecimal.ZERO) < 0) {
			throw new InvalidQueryParameterException("minAmount", "minAmount must be zero or positive.");
		}
		if (maxAmount != null && maxAmount.compareTo(BigDecimal.ZERO) < 0) {
			throw new InvalidQueryParameterException("maxAmount", "maxAmount must be zero or positive.");
		}
		if (minAmount != null && maxAmount != null && minAmount.compareTo(maxAmount) > 0) {
			throw new InvalidQueryParameterException("minAmount",
					"minAmount must be less than or equal to maxAmount.");
		}
		if (updatedAfter != null && updatedBefore != null && updatedAfter.isAfter(updatedBefore)) {
			throw new InvalidQueryParameterException("updatedAfter",
					"updatedAfter must not be after updatedBefore.");
		}

		return new PaymentProjectionFilter(normalizedStatus, normalizedCurrency, minAmount, maxAmount, updatedAfter,
				updatedBefore);
	}

	private static String trimToNull(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

}
