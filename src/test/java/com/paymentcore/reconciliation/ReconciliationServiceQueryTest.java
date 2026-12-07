package com.paymentcore.reconciliation;

import com.paymentcore.common.api.PageResponse;
import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.ledger.PaymentProjectionStore;
import com.paymentcore.ledger.ProjectionRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReconciliationServiceQueryTest {

	@Test
	@SuppressWarnings("unchecked")
	void listRunsSkipsCountQueryOnPartialPage() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		ReconciliationService.RunView run = new ReconciliationService.RunView(UUID.randomUUID(), Instant.now(),
				Instant.now(), "COMPLETED", 10, 0, 0, 0, 0, 0, 0, null);
		when(jdbc.query(anyString(), any(RowMapper.class), eq(20), eq(0L))).thenReturn(List.of(run));

		ReconciliationService service = new ReconciliationService(jdbc, mock(PaymentProjectionStore.class),
				mock(PlatformTransactionManager.class), mock(DatabaseJobLock.class),
				new ReconciliationProperties(500, Duration.ofMinutes(10), Duration.ofMinutes(10)),
				new SimpleMeterRegistry());

		PageResponse<ReconciliationService.RunView> page = service.listRuns(0, 20);

		assertThat(page.totalElements()).isEqualTo(1);
		assertThat(page.content()).containsExactly(run);
		verify(jdbc, never()).queryForObject(anyString(), eq(Long.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void listRunsExecutesCountQueryWhenPageIsFull() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		ReconciliationService.RunView run = new ReconciliationService.RunView(UUID.randomUUID(), Instant.now(),
				Instant.now(), "COMPLETED", 10, 0, 0, 0, 0, 0, 0, null);
		when(jdbc.query(anyString(), any(RowMapper.class), eq(1), eq(0L))).thenReturn(List.of(run));
		when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(4L);

		ReconciliationService service = new ReconciliationService(jdbc, mock(PaymentProjectionStore.class),
				mock(PlatformTransactionManager.class), mock(DatabaseJobLock.class),
				new ReconciliationProperties(500, Duration.ofMinutes(10), Duration.ofMinutes(10)),
				new SimpleMeterRegistry());

		PageResponse<ReconciliationService.RunView> page = service.listRuns(0, 1);

		assertThat(page.totalElements()).isEqualTo(4);
		verify(jdbc).queryForObject("SELECT count(*) FROM reconciliation_runs", Long.class);
	}

	@Test
	@SuppressWarnings("unchecked")
	void repairProjectionsLocksAuthoritativePaymentsForShareInCanonicalOrderBeforeOverwriting() throws Exception {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		PaymentProjectionStore projection = mock(PaymentProjectionStore.class);
		UUID id = UUID.randomUUID();
		ProjectionRow lockedRow = new ProjectionRow(id, "CAPTURED", new BigDecimal("25.00"), "USD", 2L);

		Connection connection = mock(Connection.class);
		PreparedStatement statement = mock(PreparedStatement.class);
		Array uuidArray = mock(Array.class);
		when(connection.prepareStatement(anyString())).thenReturn(statement);
		when(connection.createArrayOf(eq("uuid"), any(Object[].class))).thenReturn(uuidArray);
		when(jdbc.query(any(PreparedStatementCreator.class), any(RowMapper.class))).thenAnswer((invocation) -> {
			PreparedStatementCreator creator = invocation.getArgument(0);
			creator.createPreparedStatement(connection);
			return List.of(lockedRow);
		});
		when(projection.overwriteAll(List.of(lockedRow))).thenReturn(1);

		ReconciliationService service = new ReconciliationService(jdbc, projection,
				mock(PlatformTransactionManager.class), mock(DatabaseJobLock.class),
				new ReconciliationProperties(500, Duration.ofMinutes(10), Duration.ofMinutes(10)),
				new SimpleMeterRegistry());

		long repaired = service.repairProjections(List.of(id));

		assertThat(repaired).isEqualTo(1);
		ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
		verify(connection).prepareStatement(sqlCaptor.capture());
		assertThat(sqlCaptor.getValue()).contains("FROM payments")
			.contains("ORDER BY id")
			.contains("FOR SHARE");
		verify(projection).overwriteAll(List.of(lockedRow));
	}

	@Test
	void propertiesRejectInvalidDurations() {
		assertThatThrownBy(() -> new ReconciliationProperties(500, Duration.ZERO, Duration.ofMinutes(10), Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ReconciliationProperties(500, Duration.ofMinutes(10), Duration.ofNanos(500_000),
				Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ReconciliationProperties(500, Duration.ofMinutes(10), Duration.ofMinutes(10),
				Duration.ofSeconds(-1)))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
