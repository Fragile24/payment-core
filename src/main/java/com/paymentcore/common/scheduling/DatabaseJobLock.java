package com.paymentcore.common.scheduling;

import com.paymentcore.common.validation.Durations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;

@Repository
public class DatabaseJobLock {

	private static final String ACQUIRE_OR_TAKEOVER_EXPIRED_LEASE_SQL = """
			INSERT INTO scheduled_job_lock (job_name, locked_until, locked_by)
			VALUES (?, now() + (? * INTERVAL '1 millisecond'), ?)
			ON CONFLICT (job_name) DO UPDATE
			SET locked_until = EXCLUDED.locked_until,
			    locked_by = EXCLUDED.locked_by
			WHERE scheduled_job_lock.locked_until <= now()
			""";

	private static final String RELEASE_OWNED_LEASE_SQL = """
			UPDATE scheduled_job_lock
			SET locked_until = now()
			WHERE job_name = ? AND locked_by = ?
			""";

	private final JdbcTemplate jdbc;

	public DatabaseJobLock(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public boolean tryAcquire(String jobName, String owner, Duration lockTtl) {
		Durations.requireNonNullAtLeastOneMillis(lockTtl, "lockTtl");
		return jdbc.update(ACQUIRE_OR_TAKEOVER_EXPIRED_LEASE_SQL, jobName, lockTtl.toMillis(), owner) == 1;
	}

	public boolean release(String jobName, String owner) {
		return jdbc.update(RELEASE_OWNED_LEASE_SQL, jobName, owner) == 1;
	}

}
