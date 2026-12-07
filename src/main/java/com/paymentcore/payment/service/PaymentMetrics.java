package com.paymentcore.payment.service;

import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.domain.PaymentAction;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class PaymentMetrics {

	static final String CREATED = "payment.created";

	static final String TRANSITION = "payment.transition";

	static final String IDEMPOTENCY_CACHE = "payment.idempotency.cache";

	private final MeterRegistry meterRegistry;

	public PaymentMetrics(MeterRegistry meterRegistry) {
		this.meterRegistry = meterRegistry;
	}

	public void recordCreated(PaymentService.CreationOutcome outcome) {
		meterRegistry.counter(CREATED, "outcome", outcome.name()).increment();
	}

	public void recordTransition(PaymentAction action, Payment.TransitionOutcome outcome) {
		meterRegistry.counter(TRANSITION, "action", action.name(), "outcome", outcome.name()).increment();
	}

	public void recordIdempotencyCache(RedisIdempotencyCache.Outcome outcome) {
		meterRegistry.counter(IDEMPOTENCY_CACHE, "outcome", outcome.metricTag()).increment();
	}

}
