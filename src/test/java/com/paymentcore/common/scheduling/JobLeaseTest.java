package com.paymentcore.common.scheduling;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobLeaseTest {

	@Test
	void returnsEmptyWhenLockIsHeldByAnotherInstance() {
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq("reconciliation"), anyString(), eq(Duration.ofSeconds(30)))).thenReturn(false);

		Optional<JobLease> lease = JobLease.tryAcquire(jobLock, "reconciliation", Duration.ofSeconds(30));

		assertThat(lease).isEmpty();
	}

	@Test
	void releasesOwnedLeaseAndNotifiesWhenLeaseExpiredBeforeRelease() {
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq("retention"), anyString(), eq(Duration.ofMinutes(1)))).thenReturn(true);
		when(jobLock.release(eq("retention"), anyString())).thenReturn(false);

		JobLease lease = JobLease.tryAcquire(jobLock, "retention", Duration.ofMinutes(1)).orElseThrow();
		AtomicBoolean expiredCallbackRan = new AtomicBoolean(false);
		AtomicReference<RuntimeException> errorSeen = new AtomicReference<>();

		lease.release(() -> expiredCallbackRan.set(true), errorSeen::set);

		verify(jobLock).release("retention", lease.owner());
		assertThat(expiredCallbackRan).isTrue();
		assertThat(errorSeen.get()).isNull();
	}

	@Test
	void forwardsReleaseFailureWithoutThrowing() {
		DatabaseJobLock jobLock = mock(DatabaseJobLock.class);
		when(jobLock.tryAcquire(eq("retention"), anyString(), eq(Duration.ofMinutes(1)))).thenReturn(true);
		RuntimeException failure = new IllegalStateException("db unavailable");
		when(jobLock.release(eq("retention"), anyString())).thenThrow(failure);

		JobLease lease = JobLease.tryAcquire(jobLock, "retention", Duration.ofMinutes(1)).orElseThrow();
		AtomicBoolean expiredCallbackRan = new AtomicBoolean(false);
		AtomicReference<RuntimeException> errorSeen = new AtomicReference<>();

		lease.release(() -> expiredCallbackRan.set(true), errorSeen::set);

		assertThat(expiredCallbackRan).isFalse();
		assertThat(errorSeen.get()).isSameAs(failure);
	}

}
