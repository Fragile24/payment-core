package com.paymentcore.retention;

import com.paymentcore.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.retention.enabled=false",
		"app.retention.batch-size=2", "app.retention.max-batches-per-run=10", "app.retention.idempotency-key-ttl=7d",
		"app.retention.processed-event-ttl=30d", "app.retention.published-outbox-ttl=14d" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RetentionIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private RetentionService retentionService;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private MeterRegistry meterRegistry;

	@BeforeEach
	void cleanState() {
		jdbc.update("DELETE FROM processed_events");
		jdbc.update("DELETE FROM payment_audit_logs");
		jdbc.update("DELETE FROM idempotency_keys");
		jdbc.update("DELETE FROM outbox_events");
		jdbc.update("DELETE FROM payments");
		jdbc.update("UPDATE scheduled_job_lock SET locked_until = now() - INTERVAL '1 day' WHERE job_name = ?",
				RetentionService.JOB_NAME);
	}

	@Test
	void supportsDryRunAndBatchedDeletionWhilePreservingFreshAndUnpublishedRows() throws Exception {
		Instant now = Instant.now();
		UUID paymentId = insertPayment(now);
		seedThreeExpiredAndOneFreshIdempotencyKey(paymentId, now);
		seedTwoExpiredAndOneFreshProcessedEvent(now);
		seedOutboxFixtureWithExpiredFreshPendingAndFailedRows(paymentId, now);

		assertDryRunReportsEligibleWithoutDeleting();
		assertLiveRunDeletesExpiredInBatchesAndPreservesFreshAndUnpublishedRows();
		assertRetentionMetricsRecorded();
	}

	@Test
	void skipsWhenAnotherInstanceHoldsTheRetentionLease() throws Exception {
		jdbc.update("""
				INSERT INTO scheduled_job_lock (job_name, locked_until, locked_by)
				VALUES (?, now() + INTERVAL '5 minutes', 'other-node')
				ON CONFLICT (job_name) DO UPDATE SET locked_until = EXCLUDED.locked_until, locked_by = EXCLUDED.locked_by
				""", RetentionService.JOB_NAME);

		assertThat(retentionService.runCleanup().outcome()).isEqualTo(RetentionOutcome.SKIPPED);

		mockMvc.perform(post("/api/v1/ops/retention/run"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("RETENTION_LEASE_HELD"));

		assertThat(meterRegistry.get("retention.runs").tag("result", "skipped").counter().count())
			.isGreaterThanOrEqualTo(2);
	}

	private void seedThreeExpiredAndOneFreshIdempotencyKey(UUID paymentId, Instant now) {
		Instant expiredAt = now.minus(10, ChronoUnit.DAYS);
		Instant freshAt = now.minus(1, ChronoUnit.DAYS);
		for (int i = 0; i < 3; i++) {
			insertIdempotencyKey(paymentId, "old-idem-" + i, expiredAt.minusSeconds(i));
		}
		insertIdempotencyKey(paymentId, "fresh-idem-0", freshAt);
	}

	private void seedTwoExpiredAndOneFreshProcessedEvent(Instant now) {
		Instant expiredAt = now.minus(45, ChronoUnit.DAYS);
		Instant freshAt = now.minus(5, ChronoUnit.DAYS);
		insertProcessedEvent(UUID.randomUUID(), "payment-projection", expiredAt);
		insertProcessedEvent(UUID.randomUUID(), "payment-projection", expiredAt.minusSeconds(10));
		insertProcessedEvent(UUID.randomUUID(), "payment-projection", freshAt);
	}

	private void seedOutboxFixtureWithExpiredFreshPendingAndFailedRows(UUID paymentId, Instant now) {
		Instant expiredAt = now.minus(20, ChronoUnit.DAYS);
		Instant freshAt = now.minus(2, ChronoUnit.DAYS);
		insertOutbox(paymentId, "PUBLISHED", expiredAt, expiredAt);
		insertOutbox(paymentId, "PUBLISHED", expiredAt.minusSeconds(5), expiredAt.minusSeconds(5));
		insertOutbox(paymentId, "PUBLISHED", freshAt, freshAt);
		insertOutbox(paymentId, "PENDING", expiredAt, null);
		insertOutbox(paymentId, "FAILED", expiredAt, null);
	}

	private void assertDryRunReportsEligibleWithoutDeleting() throws Exception {
		mockMvc.perform(post("/api/v1/ops/retention/run").param("dryRun", "true"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("DRY_RUN"))
			.andExpect(jsonPath("$.dryRun").value(true))
			.andExpect(jsonPath("$.targets[?(@.target == 'IDEMPOTENCY_KEYS')].eligibleCount").value(3))
			.andExpect(jsonPath("$.targets[?(@.target == 'IDEMPOTENCY_KEYS')].deletedCount").value(0))
			.andExpect(jsonPath("$.targets[?(@.target == 'PROCESSED_EVENTS')].eligibleCount").value(2))
			.andExpect(jsonPath("$.targets[?(@.target == 'PUBLISHED_OUTBOX')].eligibleCount").value(2));

		assertThat(count("idempotency_keys")).isEqualTo(4);
		assertThat(count("processed_events")).isEqualTo(3);
		assertThat(count("outbox_events")).isEqualTo(5);
	}

	private void assertLiveRunDeletesExpiredInBatchesAndPreservesFreshAndUnpublishedRows() throws Exception {
		mockMvc.perform(post("/api/v1/ops/retention/run").param("dryRun", "false"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("COMPLETED"))
			.andExpect(jsonPath("$.dryRun").value(false))
			.andExpect(jsonPath("$.targets[?(@.target == 'IDEMPOTENCY_KEYS')].deletedCount").value(3))
			.andExpect(jsonPath("$.targets[?(@.target == 'IDEMPOTENCY_KEYS')].batchesExecuted").value(2))
			.andExpect(jsonPath("$.targets[?(@.target == 'PROCESSED_EVENTS')].deletedCount").value(2))
			.andExpect(jsonPath("$.targets[?(@.target == 'PUBLISHED_OUTBOX')].deletedCount").value(2));

		assertThat(count("idempotency_keys")).isEqualTo(1);
		assertThat(count("processed_events")).isEqualTo(1);
		assertThat(count("outbox_events")).isEqualTo(3);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE status IN ('PENDING', 'FAILED')",
				Integer.class))
			.isEqualTo(2);
	}

	private void assertRetentionMetricsRecorded() {
		assertThat(meterRegistry.get("retention.runs").tag("result", "dry_run").counter().count())
			.isGreaterThanOrEqualTo(1);
		assertThat(meterRegistry.get("retention.runs").tag("result", "completed").counter().count())
			.isGreaterThanOrEqualTo(1);
		assertThat(meterRegistry.get("retention.deleted").tag("target", "idempotency_keys").counter().count())
			.isGreaterThanOrEqualTo(3);
		assertThat(meterRegistry.get("retention.deleted").tag("target", "processed_events").counter().count())
			.isGreaterThanOrEqualTo(2);
		assertThat(meterRegistry.get("retention.deleted").tag("target", "published_outbox").counter().count())
			.isGreaterThanOrEqualTo(2);
	}

	private UUID insertPayment(Instant createdAt) {
		UUID id = UUID.randomUUID();
		Timestamp ts = Timestamp.from(createdAt);
		jdbc.update("""
				INSERT INTO payments (id, amount, currency, status, merchant_reference, description, created_at, updated_at, version)
				VALUES (?, 10.00, 'USD', 'INITIATED', 'RET-REF', 'Retention test', ?, ?, 0)
				""", id, ts, ts);
		return id;
	}

	private void insertIdempotencyKey(UUID paymentId, String key, Instant createdAt) {
		jdbc.update("""
				INSERT INTO idempotency_keys (id, idempotency_key, request_hash, payment_id, response_body, created_at)
				VALUES (?, ?, ?, ?, '{}', ?)
				""", UUID.randomUUID(), key, "0".repeat(64), paymentId, Timestamp.from(createdAt));
	}

	private void insertProcessedEvent(UUID eventId, String consumer, Instant processedAt) {
		jdbc.update("INSERT INTO processed_events (event_id, consumer, processed_at) VALUES (?, ?, ?)", eventId,
				consumer, Timestamp.from(processedAt));
	}

	private void insertOutbox(UUID paymentId, String status, Instant createdAt, Instant publishedAt) {
		jdbc.update("""
				INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, exchange, routing_key, payload,
				    status, attempts, next_attempt_at, last_error, created_at, published_at, version)
				VALUES (?, 'PAYMENT', ?, 'payment.created', 'payment.events', 'payment.created', '{}',
				    ?, 0, NULL, NULL, ?, ?, 0)
				""", UUID.randomUUID(), paymentId, status, Timestamp.from(createdAt),
				publishedAt != null ? Timestamp.from(publishedAt) : null);
	}

	private int count(String table) {
		Integer value = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
		return value != null ? value : 0;
	}

}
