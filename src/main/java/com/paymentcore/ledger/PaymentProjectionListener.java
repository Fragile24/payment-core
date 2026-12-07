package com.paymentcore.ledger;

import com.paymentcore.payment.event.PaymentCreatedEvent;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.paymentcore.payment.event.PaymentEventType;
import com.paymentcore.payment.event.PaymentStatusChangedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "app.ledger.consumer-enabled", havingValue = "true", matchIfMissing = true)
class PaymentProjectionListener {

	private static final Logger log = LoggerFactory.getLogger(PaymentProjectionListener.class);

	private static final String CONSUMER_NAME = "payment-projection-v1";

	private static final String EVENTS_METRIC = "payment.projection.events";

	private static final String UNKNOWN_EVENT_TYPE = "UNKNOWN";

	private final PaymentProjectionStore store;

	private final JsonMapper jsonMapper;

	private final MeterRegistry meterRegistry;

	PaymentProjectionListener(PaymentProjectionStore store, JsonMapper jsonMapper, MeterRegistry meterRegistry) {
		this.store = store;
		this.jsonMapper = jsonMapper;
		this.meterRegistry = meterRegistry;
	}

	@RabbitListener(queues = "${app.messaging.projection-queue}",
			containerFactory = "ledgerListenerContainerFactory")
	public void onPaymentEvent(Message message) {
		String wireName = extractEventTypeWireName(message);
		Optional<PaymentEventType> parsedEventType = PaymentEventType.fromWireName(wireName);
		try {
			UUID deliveryId = requireDeliveryId(message);
			PaymentEventType eventType = parsedEventType
				.orElseThrow(() -> new IllegalArgumentException("Unsupported payment event type: " + wireName));
			String payload = new String(message.getBody(), StandardCharsets.UTF_8);

			boolean processed = store.claimAndApply(deliveryId, CONSUMER_NAME, decodeProjectionRow(eventType, payload));
			recordEventMetric(processed ? "processed" : "duplicate", eventType.wireName());
			if (!processed) {
				log.info("Duplicate payment event ignored deliveryId={} eventType={}", deliveryId,
						eventType.wireName());
			}
		}
		catch (RuntimeException ex) {
			recordEventMetric("failed", parsedEventType.map(PaymentEventType::wireName).orElse(UNKNOWN_EVENT_TYPE));
			log.warn("Payment event processing failed; retrying then dead-lettering eventType={}", wireName, ex);
			throw ex;
		}
	}

	private ProjectionRow decodeProjectionRow(PaymentEventType eventType, String payload) {
		return switch (eventType) {
			case CREATED -> {
				PaymentCreatedEvent event = deserialize(payload, PaymentCreatedEvent.class);
				yield new ProjectionRow(event.paymentId(), event.status(), event.amount(), event.currency(),
						event.paymentVersion());
			}
			case STATUS_CHANGED -> {
				PaymentStatusChangedEvent event = deserialize(payload, PaymentStatusChangedEvent.class);
				yield new ProjectionRow(event.paymentId(), event.toStatus(), event.amount(), event.currency(),
						event.paymentVersion());
			}
		};
	}

	private <T> T deserialize(String payload, Class<T> eventType) {
		try {
			return jsonMapper.readValue(payload, eventType);
		}
		catch (JacksonException ex) {
			throw new IllegalStateException("Could not deserialize " + eventType.getSimpleName(), ex);
		}
	}

	private void recordEventMetric(String outcome, String eventType) {
		meterRegistry.counter(EVENTS_METRIC, "outcome", outcome, "eventType", eventType).increment();
	}

	private static String extractEventTypeWireName(Message message) {
		Object header = message.getMessageProperties().getHeaders().get(PaymentEventHeaders.EVENT_TYPE);
		return header instanceof String value ? value : null;
	}

	private static UUID requireDeliveryId(Message message) {
		String messageId = message.getMessageProperties().getMessageId();
		if (messageId == null || messageId.isBlank()) {
			throw new IllegalArgumentException("Payment event is missing a message id");
		}
		return UUID.fromString(messageId);
	}

}
