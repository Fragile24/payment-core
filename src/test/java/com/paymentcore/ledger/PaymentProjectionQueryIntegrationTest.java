package com.paymentcore.ledger;

import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.payment.domain.PaymentAction;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.reconciliation.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PaymentProjectionQueryIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private PaymentService paymentService;

	@Autowired
	private AmqpAdmin amqpAdmin;

	@Autowired
	private MessagingProperties messaging;

	@Autowired
	private JdbcTemplate jdbc;

	@BeforeEach
	void cleanState() {
		amqpAdmin.initialize();
		amqpAdmin.purgeQueue(messaging.projectionQueue(), false);
		amqpAdmin.purgeQueue(messaging.projectionQueue() + ".dlq", false);
		amqpAdmin.purgeQueue(messaging.createdQueue(), false);
		amqpAdmin.purgeQueue(messaging.statusChangedQueue(), false);
		jdbc.update("DELETE FROM processed_events");
		jdbc.update("DELETE FROM payment_projection");
		jdbc.update("DELETE FROM payment_audit_logs");
		jdbc.update("DELETE FROM idempotency_keys");
		jdbc.update("DELETE FROM outbox_events");
		jdbc.update("DELETE FROM payments");
	}

	@Test
	void queriesProjectedPaymentsWithFiltersPaginationAndValidation() throws Exception {
		Instant beforeWindow = Instant.now().minusSeconds(60);

		UUID capturedId = paymentService
			.create("proj-query-0001", new CreatePaymentRequest(new BigDecimal("125.50"), "USD", "ORD-1", "first"))
			.payment()
			.id();
		paymentService.transition(capturedId, PaymentAction.AUTHORIZE);
		paymentService.transition(capturedId, PaymentAction.CAPTURE);

		UUID initiatedId = paymentService
			.create("proj-query-0002", new CreatePaymentRequest(new BigDecimal("40.00"), "EUR", "ORD-2", "second"))
			.payment()
			.id();

		await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
			mockMvc.perform(get("/api/v1/payment-projections/{id}", capturedId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.paymentId").value(capturedId.toString()))
				.andExpect(jsonPath("$.status").value("CAPTURED"))
				.andExpect(jsonPath("$.currency").value("USD"))
				.andExpect(jsonPath("$.version").value(2));

			mockMvc.perform(get("/api/v1/payment-projections/{id}", initiatedId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("INITIATED"))
				.andExpect(jsonPath("$.currency").value("EUR"));
		});

		Instant afterWindow = Instant.now().plusSeconds(60);

		mockMvc.perform(get("/api/v1/payment-projections/{id}", UUID.randomUUID()))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("PAYMENT_PROJECTION_NOT_FOUND"));

		mockMvc.perform(get("/api/v1/payment-projections").param("status", "captured")
			.param("currency", "usd")
			.param("minAmount", "100.00")
			.param("maxAmount", "200.00"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.totalElements").value(1))
			.andExpect(jsonPath("$.content", hasSize(1)))
			.andExpect(jsonPath("$.content[0].paymentId").value(capturedId.toString()));

		mockMvc.perform(get("/api/v1/payment-projections").param("updatedAfter", beforeWindow.toString())
			.param("updatedBefore", afterWindow.toString())
			.param("page", "0")
			.param("size", "1"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.totalElements").value(2))
			.andExpect(jsonPath("$.totalPages").value(2))
			.andExpect(jsonPath("$.content", hasSize(1)));

		mockMvc.perform(get("/api/v1/payment-projections").param("currency", "US"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("currency"));

		mockMvc.perform(get("/api/v1/payment-projections").param("minAmount", "200").param("maxAmount", "100"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("minAmount"));

		mockMvc.perform(get("/api/v1/payment-projections").param("size", "101"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("size"));
	}

}
