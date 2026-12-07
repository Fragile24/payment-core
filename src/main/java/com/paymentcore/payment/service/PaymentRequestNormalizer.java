package com.paymentcore.payment.service;

import com.paymentcore.common.api.QueryParameters;
import com.paymentcore.payment.domain.IdempotencyRecord;
import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.dto.CreatePaymentRequest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Currency;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

public final class PaymentRequestNormalizer {

	public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

	private static final int IDEMPOTENCY_KEY_MIN_LENGTH = 8;

	private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{"
			+ IDEMPOTENCY_KEY_MIN_LENGTH + "," + IdempotencyRecord.MAX_IDEMPOTENCY_KEY_LENGTH + "}");

	private static final String FINGERPRINT_VERSION = "v1";

	private static final String FINGERPRINT_DELIMITER = "|";

	private static final String NULL_PART_MARKER = "-1:";

	private static final String SHA_256_ALGORITHM = "SHA-256";

	private PaymentRequestNormalizer() {
	}

	public static Normalized normalize(String idempotencyKey, CreatePaymentRequest request) {
		String key = requireIdempotencyKey(idempotencyKey);
		if (request == null || request.amount() == null || request.currency() == null) {
			throw new InvalidRequestException("request", "amount and currency are required.");
		}

		BigDecimal amount = requireAmount(request.amount());
		String currency = requireCurrency(request.currency());
		String merchantReference = requireMaxLength("merchantReference",
				QueryParameters.trimToNull(request.merchantReference()), Payment.MERCHANT_REFERENCE_MAX_LENGTH);
		String description = requireMaxLength("description", QueryParameters.trimToNull(request.description()),
				Payment.DESCRIPTION_MAX_LENGTH);

		return new Normalized(key, amount, currency, merchantReference, description,
				computeSha256Fingerprint(amount, currency, merchantReference, description));
	}

	private static String requireIdempotencyKey(String rawKey) {
		if (rawKey == null || rawKey.isBlank()) {
			throw new InvalidRequestException(IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY_HEADER + " is required.");
		}
		String key = rawKey.trim();
		if (!IDEMPOTENCY_KEY_PATTERN.matcher(key).matches()) {
			throw new InvalidRequestException(IDEMPOTENCY_KEY_HEADER,
					IDEMPOTENCY_KEY_HEADER + " must be " + IDEMPOTENCY_KEY_MIN_LENGTH + "-"
							+ IdempotencyRecord.MAX_IDEMPOTENCY_KEY_LENGTH
							+ " characters and use only letters, digits, '.', '_', ':' or '-'.");
		}
		return key;
	}

	private static BigDecimal requireAmount(BigDecimal rawAmount) {
		BigDecimal amount;
		try {
			amount = rawAmount.setScale(Payment.MONEY_SCALE, RoundingMode.UNNECESSARY);
		}
		catch (ArithmeticException ex) {
			throw new InvalidRequestException("amount",
					"amount must have at most " + Payment.MONEY_SCALE + " decimal places.");
		}
		if (amount.signum() <= 0) {
			throw new InvalidRequestException("amount", "amount must be greater than zero.");
		}
		if (amount.precision() - amount.scale() > Payment.AMOUNT_MAX_INTEGER_DIGITS) {
			throw new InvalidRequestException("amount", "amount is too large.");
		}
		return amount;
	}

	private static String requireCurrency(String rawCurrency) {
		String currency = rawCurrency.trim().toUpperCase(Locale.ROOT);
		try {
			Currency.getInstance(currency);
		}
		catch (IllegalArgumentException ex) {
			throw new InvalidRequestException("currency", "currency must be a valid ISO 4217 code.");
		}
		return currency;
	}

	private static String requireMaxLength(String field, String value, int maxLength) {
		if (value != null && value.length() > maxLength) {
			throw new InvalidRequestException(field, field + " must be at most " + maxLength + " characters.");
		}
		return value;
	}

	private static String computeSha256Fingerprint(BigDecimal amount, String currency, String merchantReference,
			String description) {
		String canonicalPayload = String.join(FINGERPRINT_DELIMITER, FINGERPRINT_VERSION, amount.toPlainString(),
				currency, lengthPrefixed(merchantReference), lengthPrefixed(description));
		try {
			byte[] digest = MessageDigest.getInstance(SHA_256_ALGORITHM)
				.digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is not available in this JVM.", ex);
		}
	}

	private static String lengthPrefixed(String value) {
		return value == null ? NULL_PART_MARKER : value.length() + ":" + value;
	}

	public record Normalized(String idempotencyKey, BigDecimal amount, String currency, String merchantReference,
			String description, String requestHash) {
	}

	public static class InvalidRequestException extends RuntimeException {

		private final String field;

		public InvalidRequestException(String field, String message) {
			super(message);
			this.field = field;
		}

		public String getField() {
			return field;
		}

	}

}
