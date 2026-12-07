package com.paymentcore.dlq;

import com.paymentcore.common.api.QueryParameters;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.paymentcore.payment.event.PaymentEventType;
import com.paymentcore.payment.event.PaymentMessagingConfiguration;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class DlqOpsService {

	public static final String HEADER_REDRIVE_COUNT = "x-redrive-count";

	public static final String HEADER_REDRIVEN_FROM = "x-redriven-from";

	public static final String HEADER_REDRIVEN_AT = "x-redriven-at";

	private static final String DEFAULT_EXCHANGE = "";

	private static final String METRIC_INSPECTED = "dlq.inspected";

	private static final String METRIC_REDRIVE = "dlq.redrive";

	private static final int MAX_PEEK_LIMIT = 50;

	private static final int MAX_REDRIVE_LIMIT = 100;

	private static final long CONFIRM_TIMEOUT_MS = 5000;

	private static final Logger log = LoggerFactory.getLogger(DlqOpsService.class);

	private final AmqpAdmin amqpAdmin;

	private final RabbitTemplate rabbitTemplate;

	private final MessagingProperties messaging;

	private final MeterRegistry meterRegistry;

	private final Map<String, ManagedDlq> managedDlqs;

	public DlqOpsService(AmqpAdmin amqpAdmin, RabbitTemplate rabbitTemplate, MessagingProperties messaging,
			MeterRegistry meterRegistry) {
		this.amqpAdmin = amqpAdmin;
		this.rabbitTemplate = rabbitTemplate;
		this.messaging = messaging;
		this.meterRegistry = meterRegistry;
		this.managedDlqs = buildAllowlist(messaging);
	}

	public List<QueueSummary> listQueues() {
		return managedDlqs.values().stream().map(this::toQueueSummary).toList();
	}

	public PeekResponse peek(String queueName, int limit) {
		ManagedDlq dlq = resolveManagedDlq(queueName);
		QueryParameters.requireLimit(limit, MAX_PEEK_LIMIT);
		long queueDepth = readQueueDepth(dlq.queueName());
		List<MessageView> messages = rabbitTemplate.execute((channel) -> peekOnChannel(channel, dlq, limit));
		meterRegistry.counter(METRIC_INSPECTED, "queue", dlq.queueName()).increment();
		return new PeekResponse(dlq.queueName(), dlq.sourceQueue(), queueDepth, messages.size(), messages);
	}

	public RedriveResponse redrive(String queueName, int limit, RedriveTarget target, boolean dryRun) {
		ManagedDlq dlq = resolveManagedDlq(queueName);
		QueryParameters.requireLimit(limit, MAX_REDRIVE_LIMIT);
		RedriveTarget resolvedTarget = target != null ? target : RedriveTarget.SOURCE_QUEUE;
		List<RedrivenMessageView> results = rabbitTemplate.execute((channel) -> dryRun
				? previewRedriveBatch(channel, dlq, limit, resolvedTarget)
				: executeRedriveBatch(channel, dlq, limit, resolvedTarget));
		recordRedriveMetric(dlq.queueName(), dryRun ? "dry_run" : "redriven", results.size());
		log.info("DLQ redrive completed queue={} target={} dryRun={} count={}", dlq.queueName(), resolvedTarget, dryRun,
				results.size());
		return new RedriveResponse(dlq.queueName(), dlq.sourceQueue(), resolvedTarget, dryRun, limit, results.size(),
				results);
	}

	private QueueSummary toQueueSummary(ManagedDlq dlq) {
		QueueInformation info = amqpAdmin.getQueueInfo(dlq.queueName());
		long messageCount = info != null ? info.getMessageCount() : 0L;
		int consumerCount = info != null ? info.getConsumerCount() : 0;
		return new QueueSummary(dlq.queueName(), dlq.sourceQueue(), messageCount, consumerCount);
	}

	private long readQueueDepth(String queueName) {
		QueueInformation info = amqpAdmin.getQueueInfo(queueName);
		return info != null ? info.getMessageCount() : 0L;
	}

	private List<MessageView> peekOnChannel(Channel channel, ManagedDlq dlq, int limit) throws IOException {
		List<MessageView> views = new ArrayList<>();
		long lastDeliveryTag = 0;
		try {
			for (int i = 0; i < limit; i++) {
				GetResponse response = channel.basicGet(dlq.queueName(), false);
				if (response == null) {
					break;
				}
				lastDeliveryTag = response.getEnvelope().getDeliveryTag();
				views.add(DlqMessageCodec.toMessageView(response));
			}
		}
		finally {
			requeueUpTo(channel, lastDeliveryTag);
		}
		return List.copyOf(views);
	}

	private List<RedrivenMessageView> previewRedriveBatch(Channel channel, ManagedDlq dlq, int limit,
			RedriveTarget target) throws IOException {
		List<RedrivenMessageView> previews = new ArrayList<>();
		long lastDeliveryTag = 0;
		try {
			for (int i = 0; i < limit; i++) {
				GetResponse response = channel.basicGet(dlq.queueName(), false);
				if (response == null) {
					break;
				}
				lastDeliveryTag = response.getEnvelope().getDeliveryTag();
				previews.add(planRedrive(dlq, response, target).view());
			}
		}
		finally {
			requeueUpTo(channel, lastDeliveryTag);
		}
		return List.copyOf(previews);
	}

	private List<RedrivenMessageView> executeRedriveBatch(Channel channel, ManagedDlq dlq, int limit,
			RedriveTarget target) throws IOException {
		List<RedrivenMessageView> redriven = new ArrayList<>();
		for (int i = 0; i < limit; i++) {
			GetResponse response = channel.basicGet(dlq.queueName(), false);
			if (response == null) {
				break;
			}
			redriven.add(redriveSingleMessage(channel, dlq, response, target));
		}
		return List.copyOf(redriven);
	}

	private RedrivenMessageView redriveSingleMessage(Channel channel, ManagedDlq dlq, GetResponse response,
			RedriveTarget target) throws IOException {
		long deliveryTag = response.getEnvelope().getDeliveryTag();
		try {
			RedrivePlan plan = planRedrive(dlq, response, target);
			Message redriveMessage = DlqMessageCodec.buildRedriveMessage(response.getBody(), response.getProps(),
					dlq.queueName(), plan.view().redriveCount());
			publishConfirmed(plan.route().exchange(), plan.route().routingKey(), redriveMessage, dlq.queueName());
			channel.basicAck(deliveryTag, false);
			return plan.view();
		}
		catch (RuntimeException ex) {
			channel.basicNack(deliveryTag, false, true);
			recordRedriveMetric(dlq.queueName(), "failed", 1);
			throw ex;
		}
		catch (IOException ex) {
			requeueSingleSafely(channel, deliveryTag, ex);
			throw ex;
		}
	}

	private RedrivePlan planRedrive(ManagedDlq dlq, GetResponse response, RedriveTarget target) {
		AMQP.BasicProperties props = response.getProps();
		Map<String, Object> headers = DlqMessageCodec.headersOf(props);
		TargetRoute route = resolveTargetRoute(dlq, headers, target);
		int nextRedriveCount = DlqMessageCodec.nextRedriveCount(headers);
		String messageId = props != null ? props.getMessageId() : null;
		String eventType = DlqMessageCodec.asString(headers.get(PaymentEventHeaders.EVENT_TYPE));
		RedrivenMessageView view = new RedrivenMessageView(messageId, eventType, route.exchange(), route.routingKey(),
				nextRedriveCount);
		return new RedrivePlan(route, view);
	}

	private void publishConfirmed(String exchange, String routingKey, Message message, String dlqName) {
		CorrelationData correlationData = new CorrelationData("dlq-redrive:%s:%s".formatted(dlqName, UUID.randomUUID()));
		sendToBroker(exchange, routingKey, message, correlationData, dlqName);
		CorrelationData.Confirm confirm = receiveBrokerConfirm(correlationData, dlqName);
		verifyBrokerAcceptedAndRouted(correlationData, confirm, dlqName);
	}

	private void sendToBroker(String exchange, String routingKey, Message message, CorrelationData correlationData,
			String dlqName) {
		try {
			rabbitTemplate.send(exchange, routingKey, message, correlationData);
		}
		catch (AmqpException ex) {
			throw new OperationException("Failed to publish redrive message from " + dlqName + ": " + ex.getMessage(),
					ex);
		}
	}

	private CorrelationData.Confirm receiveBrokerConfirm(CorrelationData correlationData, String dlqName) {
		try {
			return correlationData.getFuture().get(CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException ex) {
			throw new OperationException("Broker confirm timed out while redriving from " + dlqName, ex);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new OperationException("Interrupted while waiting for broker confirm during DLQ redrive", ex);
		}
		catch (ExecutionException ex) {
			throw new OperationException("Broker confirm failed while redriving from " + dlqName, ex.getCause());
		}
	}

	private void verifyBrokerAcceptedAndRouted(CorrelationData correlationData, CorrelationData.Confirm confirm,
			String dlqName) {
		if (!confirm.ack()) {
			throw new OperationException("Broker nacked redrive message from " + dlqName + " reason=" + confirm.reason());
		}
		ReturnedMessage returned = correlationData.getReturned();
		if (returned != null) {
			throw new OperationException("Redrive message from %s was returned unroutable exchange=%s routingKey=%s"
				.formatted(dlqName, returned.getExchange(), returned.getRoutingKey()));
		}
	}

	private TargetRoute resolveTargetRoute(ManagedDlq dlq, Map<String, Object> headers, RedriveTarget target) {
		if (target == RedriveTarget.SOURCE_QUEUE) {
			return new TargetRoute(DEFAULT_EXCHANGE, dlq.sourceQueue());
		}
		String routingKey = resolveExchangeRoutingKey(dlq, headers);
		String exchange = resolveExchangeName(headers);
		return new TargetRoute(exchange, routingKey);
	}

	private String resolveExchangeRoutingKey(ManagedDlq dlq, Map<String, Object> headers) {
		String routingKey = DlqMessageCodec.parseDeaths(headers.get(DlqMessageCodec.HEADER_X_DEATH))
			.stream()
			.flatMap((entry) -> entry.routingKeys().stream())
			.filter((key) -> key != null && !key.isBlank())
			.findFirst()
			.orElse(dlq.defaultRoutingKey());
		if (routingKey == null) {
			routingKey = routingKeyForEventType(DlqMessageCodec.asString(headers.get(PaymentEventHeaders.EVENT_TYPE)));
		}
		if (routingKey == null || routingKey.isBlank()) {
			throw new OperationException("Cannot determine original exchange routing key for message in "
					+ dlq.queueName() + "; use target=SOURCE_QUEUE instead.");
		}
		return routingKey;
	}

	private String routingKeyForEventType(String eventType) {
		return PaymentEventType.fromWireName(eventType).map((type) -> switch (type) {
			case CREATED -> messaging.createdRoutingKey();
			case STATUS_CHANGED -> messaging.statusChangedRoutingKey();
		}).orElse(null);
	}

	private String resolveExchangeName(Map<String, Object> headers) {
		String exchange = DlqMessageCodec.asString(headers.get(DlqMessageCodec.HEADER_FIRST_DEATH_EXCHANGE));
		return exchange != null && !exchange.isBlank() ? exchange : messaging.exchange();
	}

	private void recordRedriveMetric(String queueName, String outcome, int count) {
		if (count > 0) {
			meterRegistry.counter(METRIC_REDRIVE, "queue", queueName, "outcome", outcome).increment(count);
		}
	}

	private ManagedDlq resolveManagedDlq(String queueName) {
		ManagedDlq dlq = managedDlqs.get(queueName);
		if (dlq == null) {
			throw new NotFoundException(queueName);
		}
		return dlq;
	}

	private static void requeueUpTo(Channel channel, long lastDeliveryTag) throws IOException {
		if (lastDeliveryTag > 0) {
			channel.basicNack(lastDeliveryTag, true, true);
		}
	}

	private static void requeueSingleSafely(Channel channel, long deliveryTag, IOException originalFailure) {
		try {
			channel.basicNack(deliveryTag, false, true);
		}
		catch (IOException suppressed) {
			originalFailure.addSuppressed(suppressed);
		}
	}

	private static Map<String, ManagedDlq> buildAllowlist(MessagingProperties messaging) {
		Map<String, ManagedDlq> map = new LinkedHashMap<>();
		register(map, messaging.createdQueue(), messaging.createdRoutingKey());
		register(map, messaging.statusChangedQueue(), messaging.statusChangedRoutingKey());
		register(map, messaging.projectionQueue(), null);
		return Map.copyOf(map);
	}

	private static void register(Map<String, ManagedDlq> map, String sourceQueue, String defaultRoutingKey) {
		String dlqName = PaymentMessagingConfiguration.deadLetterQueueName(sourceQueue);
		map.put(dlqName, new ManagedDlq(dlqName, sourceQueue, defaultRoutingKey));
	}

	public enum RedriveTarget {

		SOURCE_QUEUE, EXCHANGE

	}

	public record QueueSummary(String queueName, String sourceQueue, long messageCount, int consumerCount) {
	}

	public record DeathEntry(String queue, String exchange, List<String> routingKeys, String reason, long count,
			Instant time) {
	}

	public record MessageView(String messageId, String contentType, String eventType, String aggregateType,
			String aggregateId, int redriveCount, String firstDeathReason, String firstDeathQueue,
			String firstDeathExchange, List<DeathEntry> deaths, String payloadPreview, boolean payloadTruncated) {
	}

	public record PeekResponse(String queueName, String sourceQueue, long queueDepth, int peekedCount,
			List<MessageView> messages) {
	}

	public record RedrivenMessageView(String messageId, String eventType, String targetExchange, String targetRoutingKey,
			int redriveCount) {
	}

	public record RedriveResponse(String queueName, String sourceQueue, RedriveTarget target, boolean dryRun,
			int requestedLimit, int redrivenCount, List<RedrivenMessageView> messages) {
	}

	static class NotFoundException extends RuntimeException {

		NotFoundException(String queueName) {
			super("Dead-letter queue '" + queueName + "' is not managed by this service.");
		}

	}

	static class OperationException extends RuntimeException {

		OperationException(String message) {
			super(message);
		}

		OperationException(String message, Throwable cause) {
			super(message, cause);
		}

	}

	private record ManagedDlq(String queueName, String sourceQueue, String defaultRoutingKey) {
	}

	private record TargetRoute(String exchange, String routingKey) {
	}

	private record RedrivePlan(TargetRoute route, RedrivenMessageView view) {
	}

}
