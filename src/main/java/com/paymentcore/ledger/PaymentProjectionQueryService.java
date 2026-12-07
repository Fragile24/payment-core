package com.paymentcore.ledger;

import com.paymentcore.common.api.PageResponse;
import com.paymentcore.common.api.QueryParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentProjectionQueryService {

	private static final int MAX_PAGE_SIZE = 100;

	private final PaymentProjectionStore projectionStore;

	public PaymentProjectionQueryService(PaymentProjectionStore projectionStore) {
		this.projectionStore = projectionStore;
	}

	@Transactional(readOnly = true)
	public PaymentProjectionStore.View get(UUID paymentId) {
		return projectionStore.findById(paymentId).orElseThrow(() -> new NotFoundException(paymentId));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public PageResponse<PaymentProjectionStore.View> search(PaymentProjectionFilter rawFilter, int page, int size) {
		QueryParameters.requirePage(page, size, MAX_PAGE_SIZE);
		return projectionStore.search(rawFilter.normalized(), page, size);
	}

	static class NotFoundException extends RuntimeException {

		NotFoundException(UUID paymentId) {
			super("Payment projection for " + paymentId + " was not found.");
		}

	}

}
