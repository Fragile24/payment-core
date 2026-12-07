package com.paymentcore.common.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryParametersTest {

	@Test
	void requirePageAcceptsValidBounds() {
		assertThatCode(() -> QueryParameters.requirePage(0, 1, 100)).doesNotThrowAnyException();
		assertThatCode(() -> QueryParameters.requirePage(3, 100, 100)).doesNotThrowAnyException();
	}

	@Test
	void requirePageRejectsNegativePageOrOutOfBoundsSize() {
		assertThatThrownBy(() -> QueryParameters.requirePage(-1, 20, 100))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting(ex -> ((InvalidQueryParameterException) ex).getField())
			.isEqualTo("page");

		assertThatThrownBy(() -> QueryParameters.requirePage(0, 0, 100))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting(ex -> ((InvalidQueryParameterException) ex).getField())
			.isEqualTo("size");

		assertThatThrownBy(() -> QueryParameters.requirePage(0, 101, 100))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting(ex -> ((InvalidQueryParameterException) ex).getField())
			.isEqualTo("size");
	}

	@Test
	void requireLimitValidatesInclusiveRange() {
		assertThatCode(() -> QueryParameters.requireLimit(1, 50)).doesNotThrowAnyException();
		assertThatCode(() -> QueryParameters.requireLimit(50, 50)).doesNotThrowAnyException();

		assertThatThrownBy(() -> QueryParameters.requireLimit(0, 50))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting(ex -> ((InvalidQueryParameterException) ex).getField())
			.isEqualTo("limit");

		assertThatThrownBy(() -> QueryParameters.requireLimit(51, 50))
			.isInstanceOf(InvalidQueryParameterException.class)
			.extracting(ex -> ((InvalidQueryParameterException) ex).getField())
			.isEqualTo("limit");
	}

	@Test
	void trimToNullNormalizesBlankStringsToNull() {
		assertThat(QueryParameters.trimToNull(null)).isNull();
		assertThat(QueryParameters.trimToNull("")).isNull();
		assertThat(QueryParameters.trimToNull("   \t\n ")).isNull();
		assertThat(QueryParameters.trimToNull("  USD  ")).isEqualTo("USD");
	}

}
