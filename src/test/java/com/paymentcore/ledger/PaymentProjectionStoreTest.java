package com.paymentcore.ledger;

import com.paymentcore.common.api.PageResponse;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentProjectionStoreTest {

	@Test
	void searchSkipsCountQueryWhenFirstPageHasFewerRowsThanPageSize() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		PaymentProjectionStore.View row = new PaymentProjectionStore.View(UUID.randomUUID(), "CAPTURED",
				new BigDecimal("10.00"), "USD", 2L, Instant.now());
		when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));

		PaymentProjectionStore store = new PaymentProjectionStore(jdbc);
		PageResponse<PaymentProjectionStore.View> page = store.search(
				new PaymentProjectionFilter("CAPTURED", "USD", null, null, null, null), 0, 20);

		assertThat(page.totalElements()).isEqualTo(1);
		assertThat(page.content()).hasSize(1);
		verify(jdbc, never()).queryForObject(anyString(), eq(Long.class), any(Object[].class));
	}

	@Test
	void searchSkipsCountQueryOnPartialTrailingPage() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		PaymentProjectionStore.View row = new PaymentProjectionStore.View(UUID.randomUUID(), "INITIATED",
				new BigDecimal("25.00"), "EUR", 0L, Instant.now());
		when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));

		PaymentProjectionStore store = new PaymentProjectionStore(jdbc);
		PageResponse<PaymentProjectionStore.View> page = store
			.search(new PaymentProjectionFilter(null, null, null, null, null, null), 2, 10);

		assertThat(page.totalElements()).isEqualTo(21);
		verify(jdbc, never()).queryForObject(anyString(), eq(Long.class), any(Object[].class));
	}

	@Test
	void searchRunsCountQueryWhenPageIsFull() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		PaymentProjectionStore.View row = new PaymentProjectionStore.View(UUID.randomUUID(), "INITIATED",
				new BigDecimal("25.00"), "EUR", 0L, Instant.now());
		when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));
		when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(5L);

		PaymentProjectionStore store = new PaymentProjectionStore(jdbc);
		PageResponse<PaymentProjectionStore.View> page = store
			.search(new PaymentProjectionFilter(null, null, null, null, null, null), 0, 1);

		assertThat(page.totalElements()).isEqualTo(5);
		verify(jdbc).queryForObject(anyString(), eq(Long.class), any(Object[].class));
	}

	@Test
	void overwriteAllShortCircuitsEmptyInputWithoutTouchingDatabase() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		PaymentProjectionStore store = new PaymentProjectionStore(jdbc);

		assertThat(store.overwriteAll(List.of())).isZero();
		verify(jdbc, never()).update(any(PreparedStatementCreator.class));
	}

	@Test
	void claimAndApplyExecutesSingleCteQuery() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		UUID deliveryId = UUID.randomUUID();
		ProjectionRow row = new ProjectionRow(UUID.randomUUID(), "INITIATED", new BigDecimal("10.00"), "USD", 0L);
		when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(deliveryId), eq("payment-projection-v1"),
				eq(row.paymentId()), eq(row.status()), eq(row.amount()), eq(row.currency()), eq(row.version())))
			.thenReturn(Boolean.TRUE);

		PaymentProjectionStore store = new PaymentProjectionStore(jdbc);
		assertThat(store.claimAndApply(deliveryId, "payment-projection-v1", row)).isTrue();
	}

}
