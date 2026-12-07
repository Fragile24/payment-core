package com.paymentcore.common.scheduling;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;

/**
 * A lease stored in {@code scheduled_job_lock}, the same idea as ShedLock
 * without an extra dependency.
 *
 * <p>A single {@code INSERT ... ON CONFLICT (job_name) DO UPDATE ... WHERE
 * locked_until <= now()} is atomic in PostgreSQL and evaluates both lease
 * expiration and the new lease deadline against PostgreSQL's own {@code now()}
 * clock, eliminating JVM-vs-database clock skew. If the lease holder crashes,
 * the lease expires after {@code lockTtl} and the next tick takes over.</p>
 */
@Repository
public class DatabaseJobLock {

	private final JdbcTemplate jdbc;

	public DatabaseJobLock(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public boolean tryAcquire(String jobName, String owner, Duration lockTtl) {
		if (lockTtl == null || lockTtl.toMillis() < 1) {
			throw new IllegalArgumentException("lockTtl must be at least 1ms");
		}
		long ttlMillis = lockTtl.toMillis();
		return jdbc.update("""
				INSERT INTO scheduled_job_lock (job_name, locked_until, locked_by)
				VALUES (?, now() + (? * INTERVAL '1 millisecond'), ?)
				ON CONFLICT (job_name) DO UPDATE
				SET locked_until = EXCLUDED.locked_until,
				    locked_by = EXCLUDED.locked_by
				WHERE scheduled_job_lock.locked_until <= now()
				""", jobName, ttlMillis, owner) == 1;
	}

	public boolean release(String jobName, String owner) {
		return jdbc.update("""
				UPDATE scheduled_job_lock
				SET locked_until = now()
				WHERE job_name = ? AND locked_by = ?
				""", jobName, owner) == 1;
	}

}
