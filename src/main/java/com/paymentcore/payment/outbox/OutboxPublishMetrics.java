package com.paymentcore.payment.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class OutboxPublishMetrics {

	static final String PUBLISH_ATTEMPTS = "outbox.publish";

	static final String PUBLISH_DURATION = "outbox.publish.duration";

	static final String REPLAYED = "outbox.replay";

	private final MeterRegistry meterRegistry;

	public OutboxPublishMetrics(MeterRegistry meterRegistry) {
		this.meterRegistry = meterRegistry;
	}

	public void recordConfirmed(Duration duration) {
		meterRegistry.counter(PUBLISH_ATTEMPTS, "result", "confirmed").increment();
		meterRegistry.timer(PUBLISH_DURATION, "result", "confirmed").record(duration);
	}

	public void recordFailed(String reason, Duration duration) {
		meterRegistry.counter(PUBLISH_ATTEMPTS, "result", "failed", "reason", reason).increment();
		meterRegistry.timer(PUBLISH_DURATION, "result", "failed", "reason", reason).record(duration);
	}

	public void recordReplayed(String mode, int count) {
		if (count > 0) {
			meterRegistry.counter(REPLAYED, "mode", mode).increment(count);
		}
	}

}
