package com.paymentcore.dlq;

import com.paymentcore.common.api.InvalidQueryParameterException;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.paymentcore.payment.event.PaymentEventType;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.LongString;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Operational service for inspecting and safely redriving allowlisted payment dead-letter queues.
 */
@Service
public class DlqOpsService {

	public static final String HEADER_REDRIVE_COUNT = "x-redrive-count";

	public static final String HEADER_REDRIVEN_FROM = "x-redriven-from";

	public static final String HEADER_REDRIVEN_AT = "x-redriven-at";

	private static final int MAX_PEEK_LIMIT = 50;

	private static final int MAX_REDRIVE_LIMIT = 100;

	private static final int MAX_PREVIEW_CHARS = 4096;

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
		List<QueueSummary> summaries = new ArrayList<>();
		for (ManagedDlq dlq : managedDlqs.values()) {
			QueueInformation info = amqpAdmin.getQueueInfo(dlq.queueName());
			summaries.add(new QueueSummary(dlq.queueName(), dlq.sourceQueue(),
					info != null ? info.getMessageCount() : 0L, info != null ? info.getConsumerCount() : 0));
		}
		return List.copyOf(summaries);
	}

	public PeekResponse peek(String queueName, int limit) {
		ManagedDlq dlq = resolveManagedDlq(queueName);
		validateLimit(limit, MAX_PEEK_LIMIT);
		QueueInformation info = amqpAdmin.getQueueInfo(dlq.queueName());
		long queueDepth = info != null ? info.getMessageCount() : 0L;
		List<MessageView> messages = rabbitTemplate.execute((channel) -> peekOnChannel(channel, dlq, limit));
		meterRegistry.counter("dlq.inspected", "queue", dlq.queueName()).increment();
		return new PeekResponse(dlq.queueName(), dlq.sourceQueue(), queueDepth, messages.size(), messages);
	}

	public RedriveResponse redrive(String queueName, int limit, RedriveTarget target, boolean dryRun) {
		ManagedDlq dlq = resolveManagedDlq(queueName);
		validateLimit(limit, MAX_REDRIVE_LIMIT);
		RedriveTarget resolvedTarget = target != null ? target : RedriveTarget.SOURCE_QUEUE;
		List<RedrivenMessageView> results = rabbitTemplate
			.execute((channel) -> redriveOnChannel(channel, dlq, limit, resolvedTarget, dryRun));
		recordRedriveMetric(dlq.queueName(), dryRun ? "dry_run" : "redriven", results.size());
		log.info("DLQ redrive completed queue={} target={} dryRun={} count={}", dlq.queueName(), resolvedTarget, dryRun,
				results.size());
		return new RedriveResponse(dlq.queueName(), dlq.sourceQueue(), resolvedTarget, dryRun, limit, results.size(),
				results);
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
				views.add(toMessageView(response));
			}
		}
		finally {
			if (lastDeliveryTag > 0) {
				channel.basicNack(lastDeliveryTag, true, true);
			}
		}
		return List.copyOf(views);
	}

	private List<RedrivenMessageView> redriveOnChannel(Channel channel, ManagedDlq dlq, int limit, RedriveTarget target,
			boolean dryRun) throws IOException {
		List<RedrivenMessageView> results = new ArrayList<>();
		long lastDryRunDeliveryTag = 0;
		try {
			for (int i = 0; i < limit; i++) {
				GetResponse response = channel.basicGet(dlq.queueName(), false);
				if (response == null) {
					break;
				}
				long deliveryTag = response.getEnvelope().getDeliveryTag();
				if (dryRun) {
					lastDryRunDeliveryTag = deliveryTag;
					AMQP.BasicProperties props = response.getProps();
					Map<String, Object> headers = props != null && props.getHeaders() != null ? props.getHeaders()
							: Map.of();
					TargetRoute route = resolveTargetRoute(dlq, headers, target);
					int nextRedriveCount = parseInt(headers.get(HEADER_REDRIVE_COUNT), 0) + 1;
					String messageId = props != null ? props.getMessageId() : null;
					String eventType = asString(headers.get(PaymentEventHeaders.EVENT_TYPE));
					results.add(new RedrivenMessageView(messageId, eventType, route.exchange(), route.routingKey(),
							nextRedriveCount));
					continue;
				}

				try {
					AMQP.BasicProperties props = response.getProps();
					Map<String, Object> headers = props != null && props.getHeaders() != null ? props.getHeaders()
							: Map.of();
					TargetRoute route = resolveTargetRoute(dlq, headers, target);
					int nextRedriveCount = parseInt(headers.get(HEADER_REDRIVE_COUNT), 0) + 1;
					String messageId = props != null ? props.getMessageId() : null;
					String eventType = asString(headers.get(PaymentEventHeaders.EVENT_TYPE));
					RedrivenMessageView view = new RedrivenMessageView(messageId, eventType, route.exchange(),
							route.routingKey(), nextRedriveCount);

					Message redriveMessage = buildRedriveMessage(response.getBody(), props, dlq.queueName(),
							nextRedriveCount);
					publishConfirmed(route.exchange(), route.routingKey(), redriveMessage, dlq.queueName());
					channel.basicAck(deliveryTag, false);
					results.add(view);
				}
				catch (RuntimeException ex) {
					channel.basicNack(deliveryTag, false, true);
					recordRedriveMetric(dlq.queueName(), "failed", 1);
					throw ex;
				}
				catch (IOException ex) {
					try {
						channel.basicNack(deliveryTag, false, true);
					}
					catch (IOException suppressed) {
						ex.addSuppressed(suppressed);
					}
					throw ex;
				}
			}
		}
		finally {
			if (dryRun && lastDryRunDeliveryTag > 0) {
				channel.basicNack(lastDryRunDeliveryTag, true, true);
			}
		}
		return List.copyOf(results);
	}

	private void publishConfirmed(String exchange, String routingKey, Message message, String dlqName) {
		CorrelationData correlationData = new CorrelationData("dlq-redrive:%s:%s".formatted(dlqName, UUID.randomUUID()));
		try {
			rabbitTemplate.send(exchange, routingKey, message, correlationData);
		}
		catch (AmqpException ex) {
			throw new OperationException("Failed to publish redrive message from " + dlqName + ": " + ex.getMessage(),
					ex);
		}

		CorrelationData.Confirm confirm;
		try {
			confirm = correlationData.getFuture().get(CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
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

		if (!confirm.ack()) {
			throw new OperationException("Broker nacked redrive message from " + dlqName + " reason=" + confirm.reason());
		}
		ReturnedMessage returned = correlationData.getReturned();
		if (returned != null) {
			throw new OperationException("Redrive message from %s was returned unroutable exchange=%s routingKey=%s"
				.formatted(dlqName, returned.getExchange(), returned.getRoutingKey()));
		}
	}

	private Message buildRedriveMessage(byte[] body, AMQP.BasicProperties props, String dlqName, int nextRedriveCount) {
		var builder = MessageBuilder.withBody(body)
			.setContentType(props != null && props.getContentType() != null ? props.getContentType()
					: MessageProperties.CONTENT_TYPE_JSON)
			.setContentEncoding(props != null && props.getContentEncoding() != null ? props.getContentEncoding()
					: StandardCharsets.UTF_8.name());
		if (props != null && props.getMessageId() != null) {
			builder.setMessageId(props.getMessageId());
		}
		if (props != null && props.getHeaders() != null) {
			props.getHeaders().forEach((key, value) -> {
				if (!isDeathHeader(key)) {
					builder.setHeader(key, value instanceof LongString ? value.toString() : value);
				}
			});
		}
		return builder.setHeader(HEADER_REDRIVE_COUNT, nextRedriveCount)
			.setHeader(HEADER_REDRIVEN_FROM, dlqName)
			.setHeader(HEADER_REDRIVEN_AT, Instant.now().toString())
			.build();
	}

	private TargetRoute resolveTargetRoute(ManagedDlq dlq, Map<String, Object> headers, RedriveTarget target) {
		if (target == RedriveTarget.SOURCE_QUEUE) {
			return new TargetRoute("", dlq.sourceQueue());
		}

		String routingKey = parseDeaths(headers.get("x-death")).stream()
			.flatMap((entry) -> entry.routingKeys().stream())
			.filter((key) -> key != null && !key.isBlank())
			.findFirst()
			.orElse(dlq.defaultRoutingKey());
		if (routingKey == null) {
			String eventType = asString(headers.get(PaymentEventHeaders.EVENT_TYPE));
			if (PaymentEventType.CREATED.wireName().equals(eventType)) {
				routingKey = messaging.createdRoutingKey();
			}
			else if (PaymentEventType.STATUS_CHANGED.wireName().equals(eventType)) {
				routingKey = messaging.statusChangedRoutingKey();
			}
		}
		if (routingKey == null || routingKey.isBlank()) {
			throw new OperationException("Cannot determine original exchange routing key for message in "
					+ dlq.queueName() + "; use target=SOURCE_QUEUE instead.");
		}

		String exchange = asString(headers.get("x-first-death-exchange"));
		return new TargetRoute(exchange != null && !exchange.isBlank() ? exchange : messaging.exchange(), routingKey);
	}

	private void recordRedriveMetric(String queueName, String outcome, int count) {
		if (count > 0) {
			meterRegistry.counter("dlq.redrive", "queue", queueName, "outcome", outcome).increment(count);
		}
	}

	private ManagedDlq resolveManagedDlq(String queueName) {
		ManagedDlq dlq = managedDlqs.get(queueName);
		if (dlq == null) {
			throw new NotFoundException(queueName);
		}
		return dlq;
	}

	private static MessageView toMessageView(GetResponse response) {
		AMQP.BasicProperties props = response.getProps();
		Map<String, Object> headers = props != null && props.getHeaders() != null ? props.getHeaders() : Map.of();
		String fullBody = new String(response.getBody(), StandardCharsets.UTF_8);
		boolean truncated = fullBody.length() > MAX_PREVIEW_CHARS;
		String preview = truncated ? fullBody.substring(0, MAX_PREVIEW_CHARS) : fullBody;
		return new MessageView(props != null ? props.getMessageId() : null,
				props != null ? props.getContentType() : null, asString(headers.get(PaymentEventHeaders.EVENT_TYPE)),
				asString(headers.get(PaymentEventHeaders.AGGREGATE_TYPE)),
				asString(headers.get(PaymentEventHeaders.AGGREGATE_ID)),
				parseInt(headers.get(HEADER_REDRIVE_COUNT), 0), asString(headers.get("x-first-death-reason")),
				asString(headers.get("x-first-death-queue")), asString(headers.get("x-first-death-exchange")),
				parseDeaths(headers.get("x-death")), preview, truncated);
	}

	private static List<DeathEntry> parseDeaths(Object rawDeaths) {
		if (!(rawDeaths instanceof List<?> list)) {
			return List.of();
		}
		List<DeathEntry> entries = new ArrayList<>();
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> map)) {
				continue;
			}
			List<String> routingKeys = new ArrayList<>();
			if (map.get("routing-keys") instanceof List<?> rkList) {
				for (Object rk : rkList) {
					String key = asString(rk);
					if (key != null) {
						routingKeys.add(key);
					}
				}
			}
			long count = map.get("count") instanceof Number number ? number.longValue() : 0L;
			Instant time = map.get("time") instanceof Date date ? date.toInstant() : null;
			entries.add(new DeathEntry(asString(map.get("queue")), asString(map.get("exchange")),
					List.copyOf(routingKeys), asString(map.get("reason")), count, time));
		}
		return List.copyOf(entries);
	}

	private static void validateLimit(int limit, int maxLimit) {
		if (limit < 1 || limit > maxLimit) {
			throw new InvalidQueryParameterException("limit", "Limit must be between 1 and " + maxLimit + ".");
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
		String dlqName = sourceQueue + ".dlq";
		map.put(dlqName, new ManagedDlq(dlqName, sourceQueue, defaultRoutingKey));
	}

	private static boolean isDeathHeader(String key) {
		return "x-death".equals(key) || key.startsWith("x-first-death-") || key.startsWith("x-last-death-");
	}

	private static String asString(Object value) {
		return value == null ? null : (value instanceof LongString ? value.toString() : String.valueOf(value));
	}

	private static int parseInt(Object value, int defaultValue) {
		if (value instanceof Number number) {
			return number.intValue();
		}
		if (value == null) {
			return defaultValue;
		}
		try {
			return Integer.parseInt(asString(value));
		}
		catch (NumberFormatException ex) {
			return defaultValue;
		}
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

	public record RedrivenMessageView(String messageId, String eventType, String targetExchange,
			String targetRoutingKey, int redriveCount) {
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

}
