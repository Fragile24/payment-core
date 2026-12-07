package com.paymentcore.common.api;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class PageResponseTest {

	@Test
	void infersTotalOnPartialFirstPageWithoutRunningCountQuery() {
		AtomicBoolean countQueryInvoked = new AtomicBoolean(false);

		PageResponse<String> response = PageResponse.fromSlice(List.of("a", "b"), 0, 5, () -> {
			countQueryInvoked.set(true);
			return 99L;
		});

		assertThat(countQueryInvoked).isFalse();
		assertThat(response.totalElements()).isEqualTo(2);
		assertThat(response.totalPages()).isEqualTo(1);
	}

	@Test
	void infersTotalOnNonEmptyFinalPageWithoutRunningCountQuery() {
		AtomicBoolean countQueryInvoked = new AtomicBoolean(false);

		PageResponse<String> response = PageResponse.fromSlice(List.of("last"), 2, 5, () -> {
			countQueryInvoked.set(true);
			return 99L;
		});

		assertThat(countQueryInvoked).isFalse();
		assertThat(response.totalElements()).isEqualTo(11);
		assertThat(response.totalPages()).isEqualTo(3);
	}

	@Test
	void invokesCountQueryWhenPageIsFullOrEmptyPastFirstPage() {
		PageResponse<String> fullPage = PageResponse.fromSlice(List.of("a", "b"), 0, 2, () -> 5L);
		assertThat(fullPage.totalElements()).isEqualTo(5);
		assertThat(fullPage.totalPages()).isEqualTo(3);

		PageResponse<String> pastEnd = PageResponse.fromSlice(List.of(), 3, 2, () -> 4L);
		assertThat(pastEnd.totalElements()).isEqualTo(4);
		assertThat(pastEnd.totalPages()).isEqualTo(2);
	}

}
