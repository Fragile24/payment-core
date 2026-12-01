package com.paymentcore.ledger;

import com.paymentcore.common.api.InvalidQueryParameterException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentProjectionFilterTest {

	@Test
	void normalizesValidFieldsAndTrimsBlanks() {
		Instant after = Instant.parse("2026-01-01T00:00:00Z");
		Instant before = Instant.parse("2026-01-02T00:00:00Z");

		PaymentProjectionFilter filter = PaymentProjectionFilter.of("  captured ", " usd ", new BigDecimal("10.00"),
				new BigDecimal("50.00"), after, before);

		assertThat(filter.status()).isEqualTo("CAPTURED");
		assertThat(filter.currency()).isEqualTo("USD");
		assertThat(filter.minAmount()).isEqualByComparingTo("10.00");
		assertThat(filter.maxAmount()).isEqualByComparingTo("50.00");
		assertThat(filter.updatedAfter()).isEqualTo(after);
		assertThat(filter.updatedBefore()).isEqualTo(before);

		PaymentProjectionFilter blankStrings = PaymentProjectionFilter.of("   ", "", null, null, null, null);
		assertThat(blankStrings.status()).isNull();
		assertThat(blankStrings.currency()).isNull();
	}

	@Test
	void rejectsInvalidCurrencyAndStatus() {
		assertThatThrownBy(() -> PaymentProjectionFilter.of(null, "US", null, null, null, null))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("currency");

		assertThatThrownBy(() -> PaymentProjectionFilter.of("CAPTURED;DROP", null, null, null, null, null))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("status");
	}

	@Test
	void rejectsNegativeOrInvertedRanges() {
		assertThatThrownBy(() -> PaymentProjectionFilter.of(null, null, new BigDecimal("-1.00"), null, null, null))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("minAmount");

		assertThatThrownBy(() -> PaymentProjectionFilter.of(null, null, null, new BigDecimal("-0.01"), null, null))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("maxAmount");

		assertThatThrownBy(() -> PaymentProjectionFilter.of(null, null, new BigDecimal("100.00"),
				new BigDecimal("50.00"), null, null))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("minAmount");

		Instant later = Instant.parse("2026-01-02T00:00:00Z");
		Instant earlier = Instant.parse("2026-01-01T00:00:00Z");
		assertThatThrownBy(() -> PaymentProjectionFilter.of(null, null, null, null, later, earlier))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting("field")
			.isEqualTo("updatedAfter");
	}

}
