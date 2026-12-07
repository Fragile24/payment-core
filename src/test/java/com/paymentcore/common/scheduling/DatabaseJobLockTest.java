package com.paymentcore.common.scheduling;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DatabaseJobLockTest {

	@Test
	void acquiresLeaseUsingDatabaseClockAndInclusiveExpiryBound() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		Duration ttl = Duration.ofMinutes(10);
		when(jdbc.update(anyString(), eq("payment-reconciliation"), eq(ttl.toMillis()), eq("node-1"))).thenReturn(1);

		DatabaseJobLock lock = new DatabaseJobLock(jdbc);
		boolean acquired = lock.tryAcquire("payment-reconciliation", "node-1", ttl);

		assertThat(acquired).isTrue();
		ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
		verify(jdbc, times(1)).update(sqlCaptor.capture(), any(), any(), any());
		assertThat(sqlCaptor.getValue()).contains("INSERT INTO scheduled_job_lock")
			.contains("now() + (? * INTERVAL '1 millisecond')")
			.contains("ON CONFLICT (job_name) DO UPDATE")
			.contains("WHERE scheduled_job_lock.locked_until <= now()");
	}

	@Test
	void returnsFalseWhenLeaseIsCurrentlyHeld() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		when(jdbc.update(anyString(), any(), any(), any())).thenReturn(0);

		DatabaseJobLock lock = new DatabaseJobLock(jdbc);
		assertThat(lock.tryAcquire("data-retention", "node-2", Duration.ofMinutes(5))).isFalse();
	}

	@Test
	void rejectsNullZeroNegativeAndSubMillisecondLockTtl() {
		DatabaseJobLock lock = new DatabaseJobLock(mock(JdbcTemplate.class));
		assertThatThrownBy(() -> lock.tryAcquire("job", "owner", null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> lock.tryAcquire("job", "owner", Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> lock.tryAcquire("job", "owner", Duration.ofSeconds(-1)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> lock.tryAcquire("job", "owner", Duration.ofNanos(500_000)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void releaseReportsWhetherCallerStillOwnedLease() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		when(jdbc.update(anyString(), eq("job"), eq("owner-1"))).thenReturn(1);
		when(jdbc.update(anyString(), eq("job"), eq("owner-2"))).thenReturn(0);

		DatabaseJobLock lock = new DatabaseJobLock(jdbc);
		assertThat(lock.release("job", "owner-1")).isTrue();
		assertThat(lock.release("job", "owner-2")).isFalse();
	}

}
