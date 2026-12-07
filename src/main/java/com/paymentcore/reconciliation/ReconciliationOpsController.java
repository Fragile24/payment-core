package com.paymentcore.reconciliation;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ops/reconciliation")
@Tag(name = "Reconciliation Operations", description = "Inspect reconciliation runs and trigger manual sweeps")
public class ReconciliationOpsController {

	private final ReconciliationService reconciliationService;

	public ReconciliationOpsController(ReconciliationService reconciliationService) {
		this.reconciliationService = reconciliationService;
	}

	@GetMapping("/runs")
	@Operation(summary = "List reconciliation runs")
	public PageResponse<ReconciliationService.RunView> listRuns(@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return reconciliationService.listRuns(page, size);
	}

	@GetMapping("/runs/{runId}")
	@Operation(summary = "Get a reconciliation run with its findings")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Reconciliation run found"),
			@ApiResponse(responseCode = "404", description = "Reconciliation run not found") })
	public ReconciliationService.RunDetail getRun(@PathVariable UUID runId) {
		return reconciliationService.getRun(runId);
	}

	@PostMapping("/runs")
	@Operation(summary = "Trigger a manual reconciliation sweep")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Reconciliation sweep completed"),
			@ApiResponse(responseCode = "409", description = "Reconciliation lease held by another instance") })
	public ResponseEntity<ReconciliationService.TriggerResponse> triggerRun() {
		return ResponseEntity.ok(reconciliationService.triggerManual());
	}

	@ExceptionHandler(ReconciliationService.RunNotFoundException.class)
	ProblemDetail handleRunNotFound(ReconciliationService.RunNotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "RECONCILIATION_RUN_NOT_FOUND",
				"Reconciliation run not found", ex.getMessage(), request);
	}

	@ExceptionHandler(ReconciliationService.LeaseHeldException.class)
	ProblemDetail handleLeaseHeld(ReconciliationService.LeaseHeldException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.CONFLICT, "RECONCILIATION_LEASE_HELD",
				"Reconciliation lease held", ex.getMessage(), request);
	}

}
