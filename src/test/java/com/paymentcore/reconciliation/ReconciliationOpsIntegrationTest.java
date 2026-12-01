package com.paymentcore.reconciliation;

import com.jayway.jsonpath.JsonPath;
import com.paymentcore.TestcontainersConfiguration;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = { "app.reconciliation.enabled=false", "app.ledger.consumer-enabled=false" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ReconciliationOpsIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private PaymentService paymentService;

	@Autowired
	private JdbcTemplate jdbc;

	@BeforeEach
	void cleanState() {
		jdbc.update("DELETE FROM reconciliation_findings");
		jdbc.update("DELETE FROM reconciliation_runs");
		jdbc.update("DELETE FROM payment_projection");
		jdbc.update("DELETE FROM processed_events");
		jdbc.update("DELETE FROM payment_audit_logs");
		jdbc.update("DELETE FROM idempotency_keys");
		jdbc.update("DELETE FROM outbox_events");
		jdbc.update("DELETE FROM payments");
		jdbc.update("UPDATE scheduled_job_lock SET locked_until = now() - INTERVAL '1 day' WHERE job_name = ?",
				ReconciliationService.JOB_NAME);
	}

	@Test
	void triggersManualSweepAndExposesRunHistoryAndFindings() throws Exception {
		UUID paymentId = paymentService
			.create("recon-ops-0001", new CreatePaymentRequest(new BigDecimal("42.00"), "USD", "ORDER-OPS-1", "test"))
			.payment()
			.id();

		MvcResult triggerResult = mockMvc.perform(post("/api/v1/ops/reconciliation/runs"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("COMPLETED"))
			.andExpect(jsonPath("$.run.status").value("COMPLETED"))
			.andExpect(jsonPath("$.run.paymentsChecked").value(1))
			.andExpect(jsonPath("$.run.mismatches").value(1))
			.andExpect(jsonPath("$.run.repaired").value(1))
			.andReturn();

		String runId = JsonPath.read(triggerResult.getResponse().getContentAsString(), "$.run.id");

		mockMvc.perform(get("/api/v1/ops/reconciliation/runs"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.totalElements").value(1))
			.andExpect(jsonPath("$.content[0].id").value(runId))
			.andExpect(jsonPath("$.content[0].status").value("COMPLETED"));

		mockMvc.perform(get("/api/v1/ops/reconciliation/runs/{runId}", runId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.run.id").value(runId))
			.andExpect(jsonPath("$.findings", hasSize(1)))
			.andExpect(jsonPath("$.findings[0].type").value("MISSING_PROJECTION"))
			.andExpect(jsonPath("$.findings[0].paymentId").value(paymentId.toString()));

		mockMvc.perform(get("/api/v1/ops/reconciliation/runs/{runId}", UUID.randomUUID()))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("RECONCILIATION_RUN_NOT_FOUND"));

		mockMvc.perform(get("/api/v1/ops/reconciliation/runs").param("page", "-1"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("page"));

		mockMvc.perform(get("/api/v1/ops/reconciliation/runs").param("size", "101"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
			.andExpect(jsonPath("$.field").value("size"));
	}

	@Test
	void returnsConflictWhenReconciliationLeaseIsHeld() throws Exception {
		jdbc.update(
				"UPDATE scheduled_job_lock SET locked_until = now() + INTERVAL '5 minutes', locked_by = 'other-instance' WHERE job_name = ?",
				ReconciliationService.JOB_NAME);

		mockMvc.perform(post("/api/v1/ops/reconciliation/runs"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("RECONCILIATION_LEASE_HELD"));
	}

}
