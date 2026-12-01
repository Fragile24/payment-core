package com.paymentcore.reconciliation;

import com.paymentcore.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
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
	@Operation(summary = "List reconciliation runs",
			description = "Returns paginated reconciliation runs ordered newest first.")
	public PageResponse<ReconciliationRunView> listRuns(@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return reconciliationService.listRuns(page, size);
	}

	@GetMapping("/runs/{runId}")
	@Operation(summary = "Get a reconciliation run with its findings")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Reconciliation run found"),
			@ApiResponse(responseCode = "404", description = "Reconciliation run not found") })
	public ReconciliationRunDetail getRun(@PathVariable UUID runId) {
		return reconciliationService.getRun(runId);
	}

	@PostMapping("/runs")
	@Operation(summary = "Trigger a manual reconciliation sweep",
			description = "Executes a lease-guarded reconciliation sweep on demand. Returns 409 if another instance holds the lease.")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Reconciliation sweep completed"),
			@ApiResponse(responseCode = "409", description = "Reconciliation lease held by another instance") })
	public ResponseEntity<ReconciliationTriggerResponse> triggerRun() {
		return ResponseEntity.ok(reconciliationService.triggerManual());
	}

}
