package com.paymentcore.common.scheduling;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

public final class JobLease {

	private final DatabaseJobLock jobLock;

	private final String jobName;

	private final String owner;

	private JobLease(DatabaseJobLock jobLock, String jobName, String owner) {
		this.jobLock = jobLock;
		this.jobName = jobName;
		this.owner = owner;
	}

	public static Optional<JobLease> tryAcquire(DatabaseJobLock jobLock, String jobName, Duration lockTtl) {
		String owner = UUID.randomUUID().toString();
		if (!jobLock.tryAcquire(jobName, owner, lockTtl)) {
			return Optional.empty();
		}
		return Optional.of(new JobLease(jobLock, jobName, owner));
	}

	public String owner() {
		return owner;
	}

	public void release(Runnable onExpired, Consumer<RuntimeException> onReleaseError) {
		try {
			if (!jobLock.release(jobName, owner)) {
				onExpired.run();
			}
		}
		catch (RuntimeException ex) {
			onReleaseError.accept(ex);
		}
	}

}
