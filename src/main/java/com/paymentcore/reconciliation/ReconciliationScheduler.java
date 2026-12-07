package com.paymentcore.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationScheduler {

	private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

	private final ReconciliationService reconciliationService;

	ReconciliationScheduler(ReconciliationService reconciliationService) {
		this.reconciliationService = reconciliationService;
	}

	@Scheduled(fixedDelayString = "${app.reconciliation.interval-ms}",
			initialDelayString = "${app.reconciliation.initial-delay-ms}")
	public void reconcileOnSchedule() {
		try {
			reconciliationService.reconcile();
		}
		catch (RuntimeException ex) {
			log.error("Scheduled reconciliation failed; the next tick will try again", ex);
		}
	}

}
