package com.paymentcore.dlq;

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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ops/dlq")
@Tag(name = "DLQ Operations", description = "Inspect managed RabbitMQ dead-letter queues and redrive bounded batches")
public class DlqOpsController {

	private final DlqOpsService dlqOpsService;

	public DlqOpsController(DlqOpsService dlqOpsService) {
		this.dlqOpsService = dlqOpsService;
	}

	@GetMapping
	@Operation(summary = "List managed dead-letter queues")
	public List<DlqOpsService.QueueSummary> listQueues() {
		return dlqOpsService.listQueues();
	}

	@GetMapping("/{queueName}/messages")
	@Operation(summary = "Peek dead-lettered messages")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Messages peeked"),
			@ApiResponse(responseCode = "400", description = "Invalid limit parameter"),
			@ApiResponse(responseCode = "404", description = "Queue is not a managed DLQ") })
	public DlqOpsService.PeekResponse peek(@PathVariable String queueName,
			@RequestParam(defaultValue = "10") int limit) {
		return dlqOpsService.peek(queueName, limit);
	}

	@PostMapping("/{queueName}/redrive")
	@Operation(summary = "Redrive dead-lettered messages")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Messages redriven or dry-run previewed"),
			@ApiResponse(responseCode = "400", description = "Invalid limit or target parameter"),
			@ApiResponse(responseCode = "404", description = "Queue is not a managed DLQ"),
			@ApiResponse(responseCode = "502", description = "Broker confirm failed during redrive") })
	public ResponseEntity<DlqOpsService.RedriveResponse> redrive(@PathVariable String queueName,
			@RequestParam(defaultValue = "10") int limit,
			@RequestParam(defaultValue = "SOURCE_QUEUE") DlqOpsService.RedriveTarget target,
			@RequestParam(defaultValue = "false") boolean dryRun) {
		return ResponseEntity.ok(dlqOpsService.redrive(queueName, limit, target, dryRun));
	}

	@ExceptionHandler(DlqOpsService.NotFoundException.class)
	ProblemDetail handleNotFound(DlqOpsService.NotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "DLQ_NOT_FOUND", "Dead-letter queue not found",
				ex.getMessage(), request);
	}

	@ExceptionHandler(DlqOpsService.OperationException.class)
	ProblemDetail handleOperationFailure(DlqOpsService.OperationException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.BAD_GATEWAY, "DLQ_OPERATION_FAILED", "DLQ operation failed",
				ex.getMessage(), request);
	}

}
