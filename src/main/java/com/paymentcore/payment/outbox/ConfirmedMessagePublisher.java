package com.paymentcore.payment.outbox;

import com.paymentcore.payment.event.PaymentEventHeaders;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class ConfirmedMessagePublisher {

	private final RabbitTemplate rabbitTemplate;

	private final OutboxProperties properties;

	public ConfirmedMessagePublisher(RabbitTemplate rabbitTemplate, OutboxProperties properties) {
		this.rabbitTemplate = rabbitTemplate;
		this.properties = properties;
	}

	public void publish(OutboxEvent event) {
		CorrelationData correlationData = new CorrelationData("%s:%s".formatted(event.getId(), UUID.randomUUID()));
		sendToBroker(event, correlationData);
		CorrelationData.Confirm confirm = receiveBrokerConfirm(event, correlationData);
		verifyBrokerAcceptedAndRouted(event, correlationData, confirm);
	}

	private void sendToBroker(OutboxEvent event, CorrelationData correlationData) {
		try {
			rabbitTemplate.send(event.getExchange(), event.getRoutingKey(), toAmqpMessage(event), correlationData);
		}
		catch (AmqpException ex) {
			throw new PublishException(PublishException.Reason.CONNECTION,
					"could not send outboxId=%s: %s".formatted(event.getId(), ex.getMessage()), ex);
		}
	}

	private Message toAmqpMessage(OutboxEvent event) {
		return MessageBuilder.withBody(event.getPayload().getBytes(StandardCharsets.UTF_8))
			.setContentType(MessageProperties.CONTENT_TYPE_JSON)
			.setContentEncoding(StandardCharsets.UTF_8.name())
			.setMessageId(event.getId().toString())
			.setHeader(PaymentEventHeaders.EVENT_TYPE, event.getEventType())
			.setHeader(PaymentEventHeaders.AGGREGATE_TYPE, event.getAggregateType())
			.setHeader(PaymentEventHeaders.AGGREGATE_ID, event.getAggregateId().toString())
			.setHeader(PaymentEventHeaders.OUTBOX_ATTEMPTS, event.getAttempts())
			.build();
	}

	private CorrelationData.Confirm receiveBrokerConfirm(OutboxEvent event, CorrelationData correlationData) {
		Duration confirmTimeout = properties.confirmTimeout();
		try {
			return correlationData.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException ex) {
			throw new PublishException(PublishException.Reason.TIMEOUT,
					"publisher confirm timeout after %s outboxId=%s".formatted(confirmTimeout, event.getId()), ex);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new PublishException(PublishException.Reason.INTERRUPTED,
					"interrupted while waiting for publisher confirm outboxId=" + event.getId(), ex);
		}
		catch (ExecutionException ex) {
			throw new PublishException(PublishException.Reason.CONFIRM_FAILED,
					"publisher confirm failed outboxId=" + event.getId(), ex.getCause());
		}
	}

	private void verifyBrokerAcceptedAndRouted(OutboxEvent event, CorrelationData correlationData,
			CorrelationData.Confirm confirm) {
		if (!confirm.ack()) {
			throw new PublishException(PublishException.Reason.NACK,
					"broker nacked message outboxId=%s reason=%s".formatted(event.getId(), confirm.reason()));
		}
		ReturnedMessage returned = correlationData.getReturned();
		if (returned != null) {
			throw new PublishException(PublishException.Reason.RETURNED,
					"message returned as unroutable outboxId=%s exchange=%s routingKey=%s replyCode=%d replyText=%s"
						.formatted(event.getId(), returned.getExchange(), returned.getRoutingKey(),
								returned.getReplyCode(), returned.getReplyText()));
		}
	}

	public static class PublishException extends AmqpException {

		public enum Reason {

			CONNECTION, NACK, TIMEOUT, RETURNED, INTERRUPTED, CONFIRM_FAILED

		}

		private final Reason reason;

		public PublishException(Reason reason, String message) {
			super(message);
			this.reason = reason;
		}

		public PublishException(Reason reason, String message, Throwable cause) {
			super(message, cause);
			this.reason = reason;
		}

		public Reason getReason() {
			return reason;
		}

	}

}
