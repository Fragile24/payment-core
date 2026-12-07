package com.paymentcore.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.retention.enabled", havingValue = "true", matchIfMissing = true)
class RetentionScheduler {

	private static final Logger log = LoggerFactory.getLogger(RetentionScheduler.class);

	private final RetentionService retentionService;

	RetentionScheduler(RetentionService retentionService) {
		this.retentionService = retentionService;
	}

	@Scheduled(fixedDelayString = "${app.retention.interval-ms}",
			initialDelayString = "${app.retention.initial-delay-ms}")
	public void runOnSchedule() {
		try {
			retentionService.runCleanup();
		}
		catch (RuntimeException ex) {
			log.error("Scheduled retention cleanup failed; the next tick will try again", ex);
		}
	}

}
