package com.paymentcore.payment.outbox;

import com.jayway.jsonpath.JsonPath;
import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.event.PaymentEventType;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.ledger.consumer-enabled=false",
		"app.outbox.poll-interval-ms=3600000" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OutboxOpsIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private OutboxEventRepository outboxEvents;

	@Autowired
	private AmqpAdmin amqpAdmin;

	@Autowired
	private MessagingProperties messaging;

	@Autowired
	private MeterRegistry meterRegistry;

	@BeforeEach
	void cleanState() {
		outboxEvents.deleteAll();
		amqpAdmin.initialize();
		amqpAdmin.purgeQueue(messaging.createdQueue(), false);
		amqpAdmin.purgeQueue(messaging.statusChangedQueue(), false);
	}

	@Test
	void listsGetsAndReplaysFailedOutboxEventEndToEnd() throws Exception {
		OutboxEvent failed = outboxEvents.save(failedEvent());
		OutboxEvent published = outboxEvents.save(publishedEvent());
		OutboxEvent pending = outboxEvents.save(pendingEvent());

		mockMvc.perform(get("/api/v1/ops/outbox").param("status", "FAILED"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.totalElements").value(1))
			.andExpect(jsonPath("$.content[0].id").value(failed.getId().toString()))
			.andExpect(jsonPath("$.content[0].status").value("FAILED"))
			.andExpect(jsonPath("$.content[0].payload").doesNotExist());

		mockMvc.perform(get("/api/v1/ops/outbox/{id}", failed.getId()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.id").value(failed.getId().toString()))
			.andExpect(jsonPath("$.lastError").value("broker timeout"));

		mockMvc.perform(get("/api/v1/ops/outbox/{id}", UUID.randomUUID()))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("OUTBOX_EVENT_NOT_FOUND"));

		double replaysBefore = counterCount("single");

		mockMvc.perform(post("/api/v1/ops/outbox/{id}/replay", failed.getId()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("PENDING"))
			.andExpect(jsonPath("$.attempts").value(0))
			.andExpect(jsonPath("$.lastError").value(nullValue()));

		await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
			OutboxEvent reloaded = outboxEvents.findById(failed.getId()).orElseThrow();
			assertThat(reloaded.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
			assertThat(reloaded.getPublishedAt()).isNotNull();
		});

		assertThat(counterCount("single")).isEqualTo(replaysBefore + 1);

		mockMvc.perform(post("/api/v1/ops/outbox/{id}/replay", published.getId()))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("INVALID_OUTBOX_STATE"))
			.andExpect(jsonPath("$.currentStatus").value("PUBLISHED"))
			.andExpect(jsonPath("$.targetStatus").value("PENDING"));

		mockMvc.perform(post("/api/v1/ops/outbox/{id}/replay", pending.getId()))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("INVALID_OUTBOX_STATE"))
			.andExpect(jsonPath("$.currentStatus").value("PENDING"));
	}

	@Test
	void batchReplaysFailedEventsAndValidatesLimit() throws Exception {
		OutboxEvent first = outboxEvents.save(failedEvent());
		OutboxEvent second = outboxEvents.save(failedEvent());

		double batchReplaysBefore = counterCount("batch");

		MvcResult result = mockMvc.perform(post("/api/v1/ops/outbox/replay-failed").param("limit", "10"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.replayedCount").value(2))
			.andExpect(jsonPath("$.replayedIds", hasSize(2)))
			.andReturn();

		String body = result.getResponse().getContentAsString();
		assertThat(JsonPath.<java.util.List<String>>read(body, "$.replayedIds"))
			.containsExactlyInAnyOrder(first.getId().toString(), second.getId().toString());

		await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
			assertThat(outboxEvents.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
			assertThat(outboxEvents.findById(second.getId()).orElseThrow().getStatus())
				.isEqualTo(OutboxStatus.PUBLISHED);
		});

		assertThat(counterCount("batch")).isEqualTo(batchReplaysBefore + 2);

		mockMvc.perform(post("/api/v1/ops/outbox/replay-failed").param("limit", "0"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("limit"));

		mockMvc.perform(post("/api/v1/ops/outbox/replay-failed").param("limit", "101"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("limit"));
	}

	private double counterCount(String mode) {
		var counter = meterRegistry.find(OutboxPublishMetrics.REPLAYED).tag("mode", mode).counter();
		return counter != null ? counter.count() : 0.0;
	}

	private OutboxEvent failedEvent() {
		OutboxEvent event = pendingEvent();
		event.recordFailure("broker timeout", 1, Duration.ofSeconds(10));
		return event;
	}

	private OutboxEvent publishedEvent() {
		OutboxEvent event = pendingEvent();
		event.markPublished();
		return event;
	}

	private OutboxEvent pendingEvent() {
		UUID paymentId = UUID.randomUUID();
		return OutboxEvent.pending("PAYMENT", paymentId, PaymentEventType.CREATED.wireName(), messaging.exchange(),
				messaging.createdRoutingKey(),
				"{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + paymentId
						+ "\",\"amount\":10.00,\"currency\":\"USD\",\"status\":\"INITIATED\",\"paymentVersion\":0,"
						+ "\"occurredAt\":\"2026-01-01T00:00:00Z\"}");
	}

}
