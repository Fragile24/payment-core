package com.paymentcore.dlq;

import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.event.PaymentCreatedEvent;
import com.paymentcore.payment.event.PaymentEventHeaders;
import com.paymentcore.payment.event.PaymentEventType;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.retention.enabled=false" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DlqOpsIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private AmqpAdmin amqpAdmin;

	@Autowired
	private RabbitTemplate rabbitTemplate;

	@Autowired
	private MessagingProperties messaging;

	@Autowired
	private MeterRegistry meterRegistry;

	@Autowired
	private JsonMapper jsonMapper;

	@BeforeEach
	void cleanQueues() {
		amqpAdmin.initialize();
		for (String queue : new String[] { messaging.createdQueue(), messaging.createdQueue() + ".dlq",
				messaging.statusChangedQueue(), messaging.statusChangedQueue() + ".dlq", messaging.projectionQueue(),
				messaging.projectionQueue() + ".dlq" }) {
			amqpAdmin.purgeQueue(queue, false);
		}
	}

	@Test
	void listsManagedDlqsAndPeeksPoisonMessagesWithXDeathMetadataNonDestructively() throws Exception {
		String projectionDlq = messaging.projectionQueue() + ".dlq";
		UUID deliveryId = UUID.randomUUID();
		String poisonPayload = "{not-valid-json";

		Message poison = MessageBuilder.withBody(poisonPayload.getBytes(StandardCharsets.UTF_8))
			.setContentType(MessageProperties.CONTENT_TYPE_JSON)
			.setMessageId(deliveryId.toString())
			.setHeader(PaymentEventHeaders.EVENT_TYPE, PaymentEventType.CREATED.wireName())
			.setHeader(PaymentEventHeaders.AGGREGATE_TYPE, "PAYMENT")
			.setHeader(PaymentEventHeaders.AGGREGATE_ID, UUID.randomUUID().toString())
			.build();
		rabbitTemplate.send(messaging.exchange(), messaging.createdRoutingKey(), poison);

		await().atMost(Duration.ofSeconds(15))
			.untilAsserted(() -> assertQueueDepth(projectionDlq, 1L));

		mockMvc.perform(get("/api/v1/ops/dlq"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.length()").value(3))
			.andExpect(jsonPath("$[?(@.queueName == '" + projectionDlq + "')].messageCount").value(1));

		mockMvc.perform(get("/api/v1/ops/dlq/{queueName}/messages", projectionDlq).param("limit", "10"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.queueName").value(projectionDlq))
			.andExpect(jsonPath("$.sourceQueue").value(messaging.projectionQueue()))
			.andExpect(jsonPath("$.queueDepth").value(1))
			.andExpect(jsonPath("$.peekedCount").value(1))
			.andExpect(jsonPath("$.messages[0].messageId").value(deliveryId.toString()))
			.andExpect(jsonPath("$.messages[0].eventType").value(PaymentEventType.CREATED.wireName()))
			.andExpect(jsonPath("$.messages[0].firstDeathReason").value("rejected"))
			.andExpect(jsonPath("$.messages[0].firstDeathQueue").value(messaging.projectionQueue()))
			.andExpect(jsonPath("$.messages[0].firstDeathExchange").value(messaging.exchange()))
			.andExpect(jsonPath("$.messages[0].deaths[0].routingKeys[0]").value(messaging.createdRoutingKey()))
			.andExpect(jsonPath("$.messages[0].payloadPreview").value(poisonPayload))
			.andExpect(jsonPath("$.messages[0].payloadTruncated").value(false));

		assertQueueDepth(projectionDlq, 1L);
		assertThat(meterRegistry.get("dlq.inspected").tag("queue", projectionDlq).counter().count())
			.isGreaterThanOrEqualTo(1);
	}

	@Test
	void supportsDryRunAndBoundedConfirmedRedriveToSourceQueueAndExchange() throws Exception {
		String createdDlq = messaging.createdQueue() + ".dlq";
		seedCreatedDlqMessages(3);
		await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertQueueDepth(createdDlq, 3L));

		assertDryRunPreviewsBatchWithoutMovingMessages(createdDlq);
		assertLiveBoundedRedriveMovesTwoMessagesToSourceQueue(createdDlq);
		assertRedrivenMessageCarriesAuditHeaders(createdDlq);
		assertExchangeRedriveMovesRemainingMessage(createdDlq);
	}

	@Test
	void rejectsUnknownDlqAndInvalidLimits() throws Exception {
		mockMvc.perform(get("/api/v1/ops/dlq/arbitrary.queue/messages"))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("DLQ_NOT_FOUND"));

		mockMvc.perform(post("/api/v1/ops/dlq/arbitrary.queue/redrive"))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("DLQ_NOT_FOUND"));

		String createdDlq = messaging.createdQueue() + ".dlq";
		mockMvc.perform(get("/api/v1/ops/dlq/{queueName}/messages", createdDlq).param("limit", "0"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("limit"));

		mockMvc.perform(post("/api/v1/ops/dlq/{queueName}/redrive", createdDlq).param("limit", "500"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("limit"));
	}

	private void seedCreatedDlqMessages(int count) {
		for (int i = 1; i <= count; i++) {
			UUID paymentId = UUID.randomUUID();
			PaymentCreatedEvent event = new PaymentCreatedEvent(UUID.randomUUID(), paymentId, new BigDecimal("15.00"),
					"USD", "DLQ-REF-" + i, "INITIATED", 0, Instant.now());
			Message message = MessageBuilder
				.withBody(jsonMapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8))
				.setContentType(MessageProperties.CONTENT_TYPE_JSON)
				.setMessageId(UUID.randomUUID().toString())
				.setHeader(PaymentEventHeaders.EVENT_TYPE, PaymentEventType.CREATED.wireName())
				.setHeader(PaymentEventHeaders.AGGREGATE_TYPE, "PAYMENT")
				.setHeader(PaymentEventHeaders.AGGREGATE_ID, paymentId.toString())
				.build();
			rabbitTemplate.send(messaging.deadLetterExchange(), messaging.createdQueue(), message);
		}
	}

	private void assertDryRunPreviewsBatchWithoutMovingMessages(String createdDlq) throws Exception {
		mockMvc.perform(post("/api/v1/ops/dlq/{queueName}/redrive", createdDlq).param("limit", "2")
			.param("dryRun", "true"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.dryRun").value(true))
			.andExpect(jsonPath("$.target").value("SOURCE_QUEUE"))
			.andExpect(jsonPath("$.redrivenCount").value(2))
			.andExpect(jsonPath("$.messages[0].targetRoutingKey").value(messaging.createdQueue()))
			.andExpect(jsonPath("$.messages[0].redriveCount").value(1));

		assertQueueDepth(createdDlq, 3L);
		assertQueueDepth(messaging.createdQueue(), 0L);
	}

	private void assertLiveBoundedRedriveMovesTwoMessagesToSourceQueue(String createdDlq) throws Exception {
		mockMvc.perform(post("/api/v1/ops/dlq/{queueName}/redrive", createdDlq).param("limit", "2"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.dryRun").value(false))
			.andExpect(jsonPath("$.redrivenCount").value(2));

		await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
			assertQueueDepth(createdDlq, 1L);
			assertQueueDepth(messaging.createdQueue(), 2L);
		});
	}

	private void assertRedrivenMessageCarriesAuditHeaders(String createdDlq) {
		Message firstRedriven = rabbitTemplate.receive(messaging.createdQueue(), 5000);
		assertThat(firstRedriven).isNotNull();
		assertThat(firstRedriven.getMessageProperties().getHeaders().get(DlqOpsService.HEADER_REDRIVE_COUNT))
			.isEqualTo(1);
		assertThat(firstRedriven.getMessageProperties().getHeaders().get(DlqOpsService.HEADER_REDRIVEN_FROM))
			.isEqualTo(createdDlq);
	}

	private void assertExchangeRedriveMovesRemainingMessage(String createdDlq) throws Exception {
		mockMvc.perform(post("/api/v1/ops/dlq/{queueName}/redrive", createdDlq).param("limit", "5")
			.param("target", "EXCHANGE"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.target").value("EXCHANGE"))
			.andExpect(jsonPath("$.redrivenCount").value(1))
			.andExpect(jsonPath("$.messages[0].targetExchange").value(messaging.exchange()))
			.andExpect(jsonPath("$.messages[0].targetRoutingKey").value(messaging.createdRoutingKey()));

		assertQueueDepth(createdDlq, 0L);
		assertThat(meterRegistry.get("dlq.redrive")
			.tags("queue", createdDlq, "outcome", "redriven")
			.counter()
			.count()).isGreaterThanOrEqualTo(3);
	}

	private void assertQueueDepth(String queueName, long expectedDepth) {
		assertThat(amqpAdmin.getQueueInfo(queueName).getMessageCount()).isEqualTo(expectedDepth);
	}

}
