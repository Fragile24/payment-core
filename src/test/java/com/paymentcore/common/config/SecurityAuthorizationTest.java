package com.paymentcore.common.config;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.api.PageResponse;
import com.paymentcore.dlq.DlqOpsController;
import com.paymentcore.dlq.DlqOpsService;
import com.paymentcore.ledger.PaymentProjectionController;
import com.paymentcore.ledger.PaymentProjectionQueryService;
import com.paymentcore.payment.outbox.OutboxOpsController;
import com.paymentcore.payment.outbox.OutboxOpsService;
import com.paymentcore.reconciliation.ReconciliationOpsController;
import com.paymentcore.reconciliation.ReconciliationService;
import com.paymentcore.retention.RetentionOpsController;
import com.paymentcore.retention.RetentionOutcome;
import com.paymentcore.retention.RetentionRunResult;
import com.paymentcore.retention.RetentionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = { OutboxOpsController.class, ReconciliationOpsController.class, DlqOpsController.class,
		RetentionOpsController.class, PaymentProjectionController.class },
		properties = { "app.security.mode=JWT", "app.security.ops-scope=payments:ops" })
@Import({ SecurityConfiguration.class, ApiExceptionHandler.class, SecurityAuthorizationTest.SecurityTestConfig.class })
class SecurityAuthorizationTest {

	@TestConfiguration
	@EnableConfigurationProperties(SecurityProperties.class)
	static class SecurityTestConfig {
	}

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	@MockitoBean
	private OutboxOpsService outboxOpsService;

	@MockitoBean
	private ReconciliationService reconciliationService;

	@MockitoBean
	private DlqOpsService dlqOpsService;

	@MockitoBean
	private RetentionService retentionService;

	@MockitoBean
	private PaymentProjectionQueryService projectionQueryService;

	@BeforeEach
	void stubServices() {
		when(outboxOpsService.list(any(), any())).thenReturn(Page.empty());
		when(reconciliationService.listRuns(anyInt(), anyInt())).thenReturn(PageResponse.of(List.of(), 0, 20, 0));
		when(dlqOpsService.listQueues()).thenReturn(List.of());
		when(retentionService.triggerManual(anyBoolean()))
			.thenReturn(new RetentionRunResult(RetentionOutcome.DRY_RUN, true, Instant.now(), Instant.now(), List.of()));
		when(projectionQueryService.search(any(), anyInt(), anyInt())).thenReturn(PageResponse.of(List.of(), 0, 20, 0));
	}

	@Test
	void rejectsUnauthenticatedRequestsInJwtMode() throws Exception {
		mockMvc.perform(get("/api/v1/payment-projections")).andExpect(status().isUnauthorized());
		mockMvc.perform(get("/api/v1/ops/outbox")).andExpect(status().isUnauthorized());
		mockMvc.perform(get("/api/v1/ops/reconciliation/runs")).andExpect(status().isUnauthorized());
		mockMvc.perform(get("/api/v1/ops/dlq")).andExpect(status().isUnauthorized());
		mockMvc.perform(post("/api/v1/ops/retention/run?dryRun=true")).andExpect(status().isUnauthorized());
	}

	@Test
	void requiresOpsScopeForOperationalEndpoints() throws Exception {
		mockMvc.perform(get("/api/v1/payment-projections").with(jwt())).andExpect(status().isOk());
		mockMvc.perform(get("/api/v1/ops/outbox").with(jwt())).andExpect(status().isForbidden());
		mockMvc.perform(get("/api/v1/ops/reconciliation/runs").with(jwt())).andExpect(status().isForbidden());
		mockMvc.perform(get("/api/v1/ops/dlq").with(jwt())).andExpect(status().isForbidden());
		mockMvc.perform(post("/api/v1/ops/retention/run?dryRun=true").with(jwt())).andExpect(status().isForbidden());
	}

	@Test
	void allowsOpsEndpointsWhenOpsScopeIsPresent() throws Exception {
		SimpleGrantedAuthority opsScope = new SimpleGrantedAuthority("SCOPE_payments:ops");
		mockMvc.perform(get("/api/v1/ops/outbox").with(jwt().authorities(opsScope))).andExpect(status().isOk());
		mockMvc.perform(get("/api/v1/ops/reconciliation/runs").with(jwt().authorities(opsScope)))
			.andExpect(status().isOk());
		mockMvc.perform(get("/api/v1/ops/dlq").with(jwt().authorities(opsScope))).andExpect(status().isOk());
		mockMvc.perform(post("/api/v1/ops/retention/run?dryRun=true").with(jwt().authorities(opsScope)))
			.andExpect(status().isOk());
	}

}
