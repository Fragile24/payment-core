package com.paymentcore.retention;

import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.retention.RetentionRunResult.Target;
import com.paymentcore.retention.RetentionRunResult.TargetResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetentionServiceQueryTest {

	@Test
	@SuppressWarnings("unchecked")
	void dryRunCountsAllThreeRetentionTargetsInASingleQuery() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq(RetentionService.JOB_NAME), anyString(), any(Duration.class))).thenReturn(true);
		when(jobLock.release(eq(RetentionService.JOB_NAME), anyString())).thenReturn(true);

		List<TargetResult> expected = List.of(new TargetResult(Target.IDEMPOTENCY_KEYS, Instant.now(), 3, 0, 0),
				new TargetResult(Target.PROCESSED_EVENTS, Instant.now(), 2, 0, 0),
				new TargetResult(Target.PUBLISHED_OUTBOX, Instant.now(), 5, 0, 0));
		when(jdbc.queryForObject(anyString(), any(RowMapper.class), any(Timestamp.class), any(Timestamp.class),
				any(Timestamp.class)))
			.thenReturn(expected);

		RetentionService service = new RetentionService(jdbc, mock(TransactionTemplate.class), jobLock, properties(),
				new SimpleMeterRegistry(), null, "idem:");

		RetentionRunResult result = service.runCleanup(true);

		assertThat(result.outcome()).isEqualTo(RetentionOutcome.DRY_RUN);
		assertThat(result.targets()).hasSize(3);
		verify(jdbc, times(1)).queryForObject(anyString(), any(RowMapper.class), any(Timestamp.class),
				any(Timestamp.class), any(Timestamp.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void liveRunDeletesUsingCtidSkipLockedAndEvictsDeletedIdempotencyKeysFromRedis() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		TransactionTemplate transactions = mock(TransactionTemplate.class);
		when(transactions.execute(any(TransactionCallback.class)))
			.thenAnswer((invocation) -> ((TransactionCallback<?>) invocation.getArgument(0)).doInTransaction(null));
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq(RetentionService.JOB_NAME), anyString(), any(Duration.class))).thenReturn(true);
		when(jobLock.release(eq(RetentionService.JOB_NAME), anyString())).thenReturn(true);

		when(jdbc.queryForList(anyString(), eq(String.class), any(Timestamp.class), eq(100)))
			.thenReturn(List.of("key-1", "key-2"));
		when(jdbc.update(anyString(), any(Timestamp.class), eq(100))).thenReturn(1);

		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
		when(redisProvider.getIfAvailable()).thenReturn(redis);

		RetentionService service = new RetentionService(jdbc, transactions, jobLock, properties(),
				new SimpleMeterRegistry(), redisProvider, "idem:");

		RetentionRunResult result = service.runCleanup(false);

		assertThat(result.outcome()).isEqualTo(RetentionOutcome.COMPLETED);

		ArgumentCaptor<String> idempSqlCaptor = ArgumentCaptor.forClass(String.class);
		verify(jdbc, times(1)).queryForList(idempSqlCaptor.capture(), eq(String.class), any(Timestamp.class), eq(100));
		assertThat(idempSqlCaptor.getValue()).contains("SELECT ctid")
			.contains("FOR UPDATE SKIP LOCKED")
			.contains("USING batch")
			.contains("RETURNING target.idempotency_key");

		verify(redis).delete(List.of("idem:key-1", "idem:key-2"));

		ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
		verify(jdbc, times(2)).update(sqlCaptor.capture(), any(Timestamp.class), eq(100));
		assertThat(sqlCaptor.getAllValues()).allSatisfy((sql) -> assertThat(sql).contains("SELECT ctid")
			.contains("FOR UPDATE SKIP LOCKED")
			.contains("USING batch"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void cappedLiveRunCountsRemainingEligibleRowsSoEligibleCountExceedsDeletedCount() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		TransactionTemplate transactions = mock(TransactionTemplate.class);
		when(transactions.execute(any(TransactionCallback.class)))
			.thenAnswer((invocation) -> ((TransactionCallback<?>) invocation.getArgument(0)).doInTransaction(null));
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq(RetentionService.JOB_NAME), anyString(), any(Duration.class))).thenReturn(true);
		when(jobLock.release(eq(RetentionService.JOB_NAME), anyString())).thenReturn(true);

		RetentionProperties cappedProps = new RetentionProperties(true, 3600000L, 60000L, 2, 1, Duration.ofDays(7),
				Duration.ofDays(30), Duration.ofDays(14), Duration.ofMinutes(10), false);

		when(jdbc.queryForList(anyString(), eq(String.class), any(Timestamp.class), eq(2)))
			.thenReturn(List.of("k1", "k2"));
		when(jdbc.update(anyString(), any(Timestamp.class), eq(2))).thenReturn(2, 1);
		when(jdbc.queryForObject(eq("SELECT count(*) FROM idempotency_keys WHERE created_at < ?"), eq(Long.class),
				any(Timestamp.class)))
			.thenReturn(5L);
		when(jdbc.queryForObject(eq("SELECT count(*) FROM processed_events WHERE processed_at < ?"), eq(Long.class),
				any(Timestamp.class)))
			.thenReturn(3L);

		RetentionService service = new RetentionService(jdbc, transactions, jobLock, cappedProps,
				new SimpleMeterRegistry(), null, "idem:");

		RetentionRunResult result = service.runCleanup(false);

		TargetResult idemp = result.targets().get(0);
		TargetResult processed = result.targets().get(1);
		TargetResult outbox = result.targets().get(2);
		assertThat(idemp.deletedCount()).isEqualTo(2);
		assertThat(idemp.eligibleCount()).isEqualTo(7);
		assertThat(processed.deletedCount()).isEqualTo(2);
		assertThat(processed.eligibleCount()).isEqualTo(5);
		assertThat(outbox.deletedCount()).isEqualTo(1);
		assertThat(outbox.eligibleCount()).isEqualTo(1);
	}

	@Test
	void propertiesRejectSubMillisecondDurations() {
		assertThatThrownBy(() -> new RetentionProperties(true, 3600000L, 60000L, 100, 10, Duration.ofNanos(500_000),
				Duration.ofDays(30), Duration.ofDays(14), Duration.ofMinutes(10), false))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RetentionProperties(true, 3600000L, 60000L, 100, 10, Duration.ofDays(7),
				Duration.ofDays(30), Duration.ofDays(14), Duration.ofNanos(500_000), false))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private RetentionProperties properties() {
		return new RetentionProperties(true, 3600000L, 60000L, 100, 10, Duration.ofDays(7), Duration.ofDays(30),
				Duration.ofDays(14), Duration.ofMinutes(10), false);
	}

}
