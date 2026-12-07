package com.paymentcore.dlq;

import com.paymentcore.dlq.DlqOpsService.DeathEntry;
import com.paymentcore.dlq.DlqOpsService.MessageView;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.LongString;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageBuilderSupport;
import org.springframework.amqp.core.MessageProperties;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

final class DlqMessageCodec {

	static final String HEADER_X_DEATH = "x-death";

	static final String HEADER_FIRST_DEATH_REASON = "x-first-death-reason";

	static final String HEADER_FIRST_DEATH_QUEUE = "x-first-death-queue";

	static final String HEADER_FIRST_DEATH_EXCHANGE = "x-first-death-exchange";

	private static final int MAX_PREVIEW_CHARS = 4096;

	private DlqMessageCodec() {
	}

	static Map<String, Object> headersOf(AMQP.BasicProperties props) {
		return props != null && props.getHeaders() != null ? props.getHeaders() : Map.of();
	}

	static int nextRedriveCount(Map<String, Object> headers) {
		return parseInt(headers.get(DlqOpsService.HEADER_REDRIVE_COUNT), 0) + 1;
	}

	static MessageView toMessageView(GetResponse response) {
		AMQP.BasicProperties props = response.getProps();
		Map<String, Object> headers = headersOf(props);
		String fullBody = new String(response.getBody(), StandardCharsets.UTF_8);
		boolean truncated = fullBody.length() > MAX_PREVIEW_CHARS;
		String preview = truncated ? fullBody.substring(0, MAX_PREVIEW_CHARS) : fullBody;
		return new MessageView(props != null ? props.getMessageId() : null,
				props != null ? props.getContentType() : null, asString(headers.get(PaymentEventHeaders.EVENT_TYPE)),
				asString(headers.get(PaymentEventHeaders.AGGREGATE_TYPE)),
				asString(headers.get(PaymentEventHeaders.AGGREGATE_ID)),
				parseInt(headers.get(DlqOpsService.HEADER_REDRIVE_COUNT), 0),
				asString(headers.get(HEADER_FIRST_DEATH_REASON)), asString(headers.get(HEADER_FIRST_DEATH_QUEUE)),
				asString(headers.get(HEADER_FIRST_DEATH_EXCHANGE)), parseDeaths(headers.get(HEADER_X_DEATH)), preview,
				truncated);
	}

	static Message buildRedriveMessage(byte[] body, AMQP.BasicProperties props, String dlqName, int nextRedriveCount) {
		String contentType = props != null && props.getContentType() != null ? props.getContentType()
				: MessageProperties.CONTENT_TYPE_JSON;
		String contentEncoding = props != null && props.getContentEncoding() != null ? props.getContentEncoding()
				: StandardCharsets.UTF_8.name();

		MessageBuilderSupport<Message> builder = MessageBuilder.withBody(body)
			.setContentType(contentType)
			.setContentEncoding(contentEncoding);
		if (props != null && props.getMessageId() != null) {
			builder.setMessageId(props.getMessageId());
		}
		copyNonDeathHeaders(headersOf(props), builder);
		return builder.setHeader(DlqOpsService.HEADER_REDRIVE_COUNT, nextRedriveCount)
			.setHeader(DlqOpsService.HEADER_REDRIVEN_FROM, dlqName)
			.setHeader(DlqOpsService.HEADER_REDRIVEN_AT, Instant.now().toString())
			.build();
	}

	static List<DeathEntry> parseDeaths(Object rawDeaths) {
		if (!(rawDeaths instanceof List<?> list)) {
			return List.of();
		}
		List<DeathEntry> entries = new ArrayList<>();
		for (Object item : list) {
			if (item instanceof Map<?, ?> map) {
				entries.add(parseDeathEntry(map));
			}
		}
		return List.copyOf(entries);
	}

	static String asString(Object value) {
		if (value == null) {
			return null;
		}
		return value instanceof LongString ? value.toString() : String.valueOf(value);
	}

	private static void copyNonDeathHeaders(Map<String, Object> headers, MessageBuilderSupport<Message> builder) {
		headers.forEach((key, value) -> {
			if (!isRabbitDeathHeader(key)) {
				builder.setHeader(key, value instanceof LongString ? value.toString() : value);
			}
		});
	}

	private static DeathEntry parseDeathEntry(Map<?, ?> map) {
		List<String> routingKeys = extractRoutingKeys(map.get("routing-keys"));
		long count = map.get("count") instanceof Number number ? number.longValue() : 0L;
		Instant time = map.get("time") instanceof Date date ? date.toInstant() : null;
		return new DeathEntry(asString(map.get("queue")), asString(map.get("exchange")), routingKeys,
				asString(map.get("reason")), count, time);
	}

	private static List<String> extractRoutingKeys(Object rawRoutingKeys) {
		if (!(rawRoutingKeys instanceof List<?> rkList)) {
			return List.of();
		}
		List<String> routingKeys = new ArrayList<>();
		for (Object rk : rkList) {
			String key = asString(rk);
			if (key != null) {
				routingKeys.add(key);
			}
		}
		return List.copyOf(routingKeys);
	}

	private static boolean isRabbitDeathHeader(String key) {
		return HEADER_X_DEATH.equals(key) || key.startsWith("x-first-death-") || key.startsWith("x-last-death-");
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

}
