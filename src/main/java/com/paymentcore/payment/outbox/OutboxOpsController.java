package com.paymentcore.payment.outbox;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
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
@RequestMapping("/api/v1/ops/outbox")
@Tag(name = "Outbox Operations", description = "Inspect and replay outbox events")
public class OutboxOpsController {

	private final OutboxOpsService outboxOpsService;

	public OutboxOpsController(OutboxOpsService outboxOpsService) {
		this.outboxOpsService = outboxOpsService;
	}

	@GetMapping
	@Operation(summary = "List outbox events")
	public PageResponse<OutboxOpsService.EventResponse> list(@RequestParam(required = false) OutboxStatus status,
			@ParameterObject @PageableDefault(size = 20) Pageable pageable) {
		return PageResponse.from(outboxOpsService.list(status, pageable));
	}

	@GetMapping("/{outboxEventId}")
	@Operation(summary = "Get an outbox event by id")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Outbox event found"),
			@ApiResponse(responseCode = "404", description = "Outbox event not found") })
	public OutboxOpsService.EventResponse get(@PathVariable UUID outboxEventId) {
		return outboxOpsService.get(outboxEventId);
	}

	@PostMapping("/{outboxEventId}/replay")
	@Operation(summary = "Replay a failed outbox event")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Outbox event queued for replay"),
			@ApiResponse(responseCode = "404", description = "Outbox event not found"),
			@ApiResponse(responseCode = "409", description = "Outbox event is not in FAILED state") })
	public ResponseEntity<OutboxOpsService.EventResponse> replay(@PathVariable UUID outboxEventId) {
		return ResponseEntity.ok(outboxOpsService.replay(outboxEventId));
	}

	@PostMapping("/replay-failed")
	@Operation(summary = "Batch replay failed outbox events")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Failed outbox events queued for replay"),
			@ApiResponse(responseCode = "400", description = "Invalid limit parameter") })
	public ResponseEntity<OutboxOpsService.BatchReplayResponse> replayFailed(
			@RequestParam(defaultValue = "50") int limit) {
		return ResponseEntity.ok(outboxOpsService.replayFailed(limit));
	}

	@ExceptionHandler(OutboxOpsService.NotFoundException.class)
	ProblemDetail handleNotFound(OutboxOpsService.NotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "OUTBOX_EVENT_NOT_FOUND", "Outbox event not found",
				ex.getMessage(), request);
	}

	@ExceptionHandler(OutboxEvent.StateException.class)
	ProblemDetail handleInvalidState(OutboxEvent.StateException ex, HttpServletRequest request) {
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.CONFLICT, "INVALID_OUTBOX_STATE",
				"Invalid outbox state transition", ex.getMessage(), request);
		problem.setProperty("currentStatus", ex.getCurrentStatus());
		problem.setProperty("targetStatus", ex.getTargetStatus());
		return problem;
	}

}
