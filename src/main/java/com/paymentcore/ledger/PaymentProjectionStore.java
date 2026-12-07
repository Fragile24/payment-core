package com.paymentcore.ledger;

import com.paymentcore.common.api.PageResponse;
import com.paymentcore.payment.event.PaymentCreatedEvent;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.paymentcore.payment.event.PaymentEventType;
import com.paymentcore.payment.event.PaymentStatusChangedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL reads/writes and RabbitMQ consumer for the {@code payment_projection} read model.
 */
@Repository
public class PaymentProjectionStore {

	private static final String CLAIM_AND_APPLY = """
			WITH claimed AS (
			    INSERT INTO processed_events (event_id, consumer, processed_at)
			    VALUES (?, ?, now())
			    ON CONFLICT DO NOTHING
			    RETURNING 1
			),
			upserted AS (
			    INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
			    SELECT ?::uuid, ?::varchar, ?::numeric, ?::varchar, ?::bigint, now()
			    FROM claimed
			    ON CONFLICT (payment_id) DO UPDATE SET
			        status = excluded.status,
			        amount = excluded.amount,
			        currency = excluded.currency,
			        version = excluded.version,
			        updated_at = now()
			    WHERE payment_projection.version < excluded.version
			)
			SELECT EXISTS (SELECT 1 FROM claimed)
			""";

	private static final String BATCH_UPSERT = """
			INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
			SELECT u.payment_id, u.status, u.amount, u.currency, u.version, now()
			FROM unnest(?::uuid[], ?::varchar[], ?::numeric[], ?::varchar[], ?::bigint[])
			    AS u(payment_id, status, amount, currency, version)
			ON CONFLICT (payment_id) DO UPDATE SET
			    status = excluded.status,
			    amount = excluded.amount,
			    currency = excluded.currency,
			    version = excluded.version,
			    updated_at = now()
			WHERE payment_projection.status IS DISTINCT FROM excluded.status
			   OR payment_projection.amount IS DISTINCT FROM excluded.amount
			   OR payment_projection.currency IS DISTINCT FROM excluded.currency
			   OR payment_projection.version IS DISTINCT FROM excluded.version
			""";

	private static final RowMapper<View> VIEW_ROW_MAPPER = (rs, rowNum) -> new View(
			rs.getObject("payment_id", UUID.class), rs.getString("status"), rs.getBigDecimal("amount"),
			rs.getString("currency"), rs.getLong("version"), rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;

	public PaymentProjectionStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public boolean claimAndApply(UUID eventId, String consumer, ProjectionRow row) {
		return Boolean.TRUE.equals(jdbc.queryForObject(CLAIM_AND_APPLY, Boolean.class, eventId, consumer,
				row.paymentId(), row.status(), row.amount(), row.currency(), row.version()));
	}

	public int overwriteAll(List<ProjectionRow> rows) {
		if (rows.isEmpty()) {
			return 0;
		}
		int count = rows.size();
		UUID[] paymentIds = new UUID[count];
		String[] statuses = new String[count];
		BigDecimal[] amounts = new BigDecimal[count];
		String[] currencies = new String[count];
		Long[] versions = new Long[count];
		for (int i = 0; i < count; i++) {
			ProjectionRow row = rows.get(i);
			paymentIds[i] = row.paymentId();
			statuses[i] = row.status();
			amounts[i] = row.amount();
			currencies[i] = row.currency();
			versions[i] = row.version();
		}
		return jdbc.update((Connection conn) -> {
			PreparedStatement ps = conn.prepareStatement(BATCH_UPSERT);
			ps.setArray(1, conn.createArrayOf("uuid", paymentIds));
			ps.setArray(2, conn.createArrayOf("varchar", statuses));
			ps.setArray(3, conn.createArrayOf("numeric", amounts));
			ps.setArray(4, conn.createArrayOf("varchar", currencies));
			ps.setArray(5, conn.createArrayOf("int8", versions));
			return ps;
		});
	}

	public Optional<View> findById(UUID paymentId) {
		return jdbc.query("""
				SELECT payment_id, status, amount, currency, version, updated_at
				FROM payment_projection WHERE payment_id = ?
				""", VIEW_ROW_MAPPER, paymentId).stream().findFirst();
	}

	public PageResponse<View> search(PaymentProjectionFilter filter, int page, int size) {
		List<String> predicates = new ArrayList<>();
		List<Object> params = new ArrayList<>();
		if (filter.status() != null) {
			predicates.add("status = ?");
			params.add(filter.status());
		}
		if (filter.currency() != null) {
			predicates.add("currency = ?");
			params.add(filter.currency());
		}
		if (filter.minAmount() != null) {
			predicates.add("amount >= ?");
			params.add(filter.minAmount());
		}
		if (filter.maxAmount() != null) {
			predicates.add("amount <= ?");
			params.add(filter.maxAmount());
		}
		if (filter.updatedAfter() != null) {
			predicates.add("updated_at >= ?");
			params.add(Timestamp.from(filter.updatedAfter()));
		}
		if (filter.updatedBefore() != null) {
			predicates.add("updated_at <= ?");
			params.add(Timestamp.from(filter.updatedBefore()));
		}

		String whereClause = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
		long offset = (long) page * size;
		List<Object> pageParams = new ArrayList<>(params);
		pageParams.add(size);
		pageParams.add(offset);
		List<View> rows = jdbc.query("""
				SELECT payment_id, status, amount, currency, version, updated_at
				FROM payment_projection
				""" + whereClause + " ORDER BY updated_at DESC, payment_id DESC LIMIT ? OFFSET ?", VIEW_ROW_MAPPER,
				pageParams.toArray());

		long total;
		if ((page == 0 && rows.size() < size) || (!rows.isEmpty() && rows.size() < size)) {
			total = offset + rows.size();
		}
		else {
			total = Objects.requireNonNullElse(
					jdbc.queryForObject("SELECT count(*) FROM payment_projection" + whereClause, Long.class,
							params.toArray()),
					0L);
		}
		return PageResponse.of(rows, page, size, total);
	}

	public record View(UUID paymentId, String status, BigDecimal amount, String currency, long version,
			Instant updatedAt) {
	}

	@Configuration
	static class ConsumerConfiguration {

		@Bean
		SimpleRabbitListenerContainerFactory ledgerListenerContainerFactory(ConnectionFactory connectionFactory,
				MessageConverter messageConverter) {
			SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
			factory.setConnectionFactory(connectionFactory);
			factory.setMessageConverter(messageConverter);
			factory.setDefaultRequeueRejected(false);
			factory.setConcurrentConsumers(1);
			factory.setMaxConcurrentConsumers(4);
			factory.setPrefetchCount(20);
			factory.setAdviceChain(RetryInterceptorBuilder.stateless()
				.maxRetries(2)
				.backOffOptions(500, 2.0, 5000)
				.recoverer(new RejectAndDontRequeueRecoverer())
				.build());
			return factory;
		}

		@Bean
		MessageConverter jsonMessageConverter() {
			return new JacksonJsonMessageConverter();
		}

	}

	@Component
	@ConditionalOnProperty(name = "app.ledger.consumer-enabled", havingValue = "true", matchIfMissing = true)
	static class Listener {

		private static final Logger log = LoggerFactory.getLogger(Listener.class);

		private static final String CONSUMER_NAME = "payment-projection-v1";

		private static final String EVENTS_METRIC = "payment.projection.events";

		private static final String UNKNOWN_EVENT_TYPE = "UNKNOWN";

		private final PaymentProjectionStore store;

		private final JsonMapper jsonMapper;

		private final MeterRegistry meterRegistry;

		Listener(PaymentProjectionStore store, JsonMapper jsonMapper, MeterRegistry meterRegistry) {
			this.store = store;
			this.jsonMapper = jsonMapper;
			this.meterRegistry = meterRegistry;
		}

		@RabbitListener(queues = "${app.messaging.projection-queue}",
				containerFactory = "ledgerListenerContainerFactory")
		public void onPaymentEvent(Message message) {
			String wireName = message.getMessageProperties().getHeaders().get(PaymentEventHeaders.EVENT_TYPE) instanceof String value
					? value : null;
			Optional<PaymentEventType> eventType = PaymentEventType.fromWireName(wireName);
			try {
				String messageId = message.getMessageProperties().getMessageId();
				if (messageId == null || messageId.isBlank()) {
					throw new IllegalArgumentException("Payment event is missing a message id");
				}
				UUID deliveryId = UUID.fromString(messageId);
				String payload = new String(message.getBody(), StandardCharsets.UTF_8);
				PaymentEventType type = eventType
					.orElseThrow(() -> new IllegalArgumentException("Unsupported payment event type: " + wireName));
				boolean processed = applyEvent(deliveryId, type, payload);
				meterRegistry
					.counter(EVENTS_METRIC, "outcome", processed ? "processed" : "duplicate", "eventType", type.wireName())
					.increment();
				if (!processed) {
					log.info("Duplicate payment event ignored deliveryId={} eventType={}", deliveryId, type.wireName());
				}
			}
			catch (RuntimeException ex) {
				meterRegistry.counter(EVENTS_METRIC, "outcome", "failed", "eventType",
						eventType.map(PaymentEventType::wireName).orElse(UNKNOWN_EVENT_TYPE))
					.increment();
				log.warn("Payment event processing failed; retrying then dead-lettering eventType={}", wireName, ex);
				throw ex;
			}
		}

		private boolean applyEvent(UUID deliveryId, PaymentEventType eventType, String payload) {
			ProjectionRow row = switch (eventType) {
				case CREATED -> {
					PaymentCreatedEvent e = read(payload, PaymentCreatedEvent.class);
					yield new ProjectionRow(e.paymentId(), e.status(), e.amount(), e.currency(), e.paymentVersion());
				}
				case STATUS_CHANGED -> {
					PaymentStatusChangedEvent e = read(payload, PaymentStatusChangedEvent.class);
					yield new ProjectionRow(e.paymentId(), e.toStatus(), e.amount(), e.currency(), e.paymentVersion());
				}
			};
			return store.claimAndApply(deliveryId, CONSUMER_NAME, row);
		}

		private <T> T read(String payload, Class<T> eventType) {
			try {
				return jsonMapper.readValue(payload, eventType);
			}
			catch (JacksonException ex) {
				throw new IllegalStateException("Could not deserialize " + eventType.getSimpleName(), ex);
			}
		}

	}

}
