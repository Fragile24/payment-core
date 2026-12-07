package com.paymentcore.retention;

import com.paymentcore.common.api.ApiExceptionHandler;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ops/retention")
@Tag(name = "Retention Operations", description = "Trigger lease-guarded data retention cleanup or dry-run sweeps")
public class RetentionOpsController {

	private final RetentionService retentionService;

	public RetentionOpsController(RetentionService retentionService) {
		this.retentionService = retentionService;
	}

	@PostMapping("/run")
	@Operation(summary = "Run data retention cleanup")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Retention run completed"),
			@ApiResponse(responseCode = "409", description = "Retention lease held by another instance") })
	public ResponseEntity<RetentionRunResult> run(@RequestParam(defaultValue = "false") boolean dryRun) {
		return ResponseEntity.ok(retentionService.triggerManual(dryRun));
	}

	@ExceptionHandler(RetentionService.LeaseHeldException.class)
	ProblemDetail handleLeaseHeld(RetentionService.LeaseHeldException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.CONFLICT, "RETENTION_LEASE_HELD", "Retention lease held",
				ex.getMessage(), request);
	}

}
