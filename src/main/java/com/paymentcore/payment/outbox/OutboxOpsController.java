package com.paymentcore.payment.outbox;

import com.paymentcore.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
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
	@Operation(summary = "List outbox events",
			description = "Returns a paginated list of outbox events ordered newest first, optionally filtered by status.")
	public PageResponse<OutboxEventResponse> list(@RequestParam(required = false) OutboxStatus status,
			@ParameterObject @PageableDefault(size = 20) Pageable pageable) {
		return PageResponse.from(outboxOpsService.list(status, pageable));
	}

	@GetMapping("/{outboxEventId}")
	@Operation(summary = "Get an outbox event by id")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Outbox event found"),
			@ApiResponse(responseCode = "404", description = "Outbox event not found") })
	public OutboxEventResponse get(@PathVariable UUID outboxEventId) {
		return outboxOpsService.get(outboxEventId);
	}

	@PostMapping("/{outboxEventId}/replay")
	@Operation(summary = "Replay a failed outbox event",
			description = "Resets a FAILED outbox event to PENDING with a fresh attempt budget and triggers immediate delivery.")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Outbox event queued for replay"),
			@ApiResponse(responseCode = "404", description = "Outbox event not found"),
			@ApiResponse(responseCode = "409", description = "Outbox event is not in FAILED state") })
	public ResponseEntity<OutboxEventResponse> replay(@PathVariable UUID outboxEventId) {
		return ResponseEntity.ok(outboxOpsService.replay(outboxEventId));
	}

	@PostMapping("/replay-failed")
	@Operation(summary = "Batch replay failed outbox events",
			description = "Replays up to limit FAILED outbox events (oldest first) by resetting them to PENDING.")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Failed outbox events queued for replay"),
			@ApiResponse(responseCode = "400", description = "Invalid limit parameter") })
	public ResponseEntity<OutboxBatchReplayResponse> replayFailed(@RequestParam(defaultValue = "50") int limit) {
		return ResponseEntity.ok(outboxOpsService.replayFailed(limit));
	}

}
