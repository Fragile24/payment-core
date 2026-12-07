package com.paymentcore.payment.api;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.api.PageResponse;
import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.domain.PaymentAction;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.dto.PaymentResponse;
import com.paymentcore.payment.service.PaymentRequestNormalizer;
import com.paymentcore.payment.service.PaymentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/payments")
@Tag(name = "Payments", description = "Create, transition, and inspect payments")
public class PaymentController {

	private static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";

	private static final String IDEMPOTENCY_OUTCOME_HEADER = "Idempotency-Outcome";

	private static final String TRANSITION_OUTCOME_HEADER = "Transition-Outcome";

	private final PaymentService paymentService;

	public PaymentController(PaymentService paymentService) {
		this.paymentService = paymentService;
	}

	@PostMapping
	@Operation(summary = "Create a payment")
	@ApiResponses({ @ApiResponse(responseCode = "201", description = "Payment created"),
			@ApiResponse(responseCode = "200", description = "Idempotent replay of an existing payment"),
			@ApiResponse(responseCode = "400", description = "Invalid request"),
			@ApiResponse(responseCode = "409", description = "Idempotency key reused with a different payload") })
	public ResponseEntity<PaymentResponse> create(
			@Parameter(description = "Client-generated unique key for this request.", required = true)
			@RequestHeader(PaymentRequestNormalizer.IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
			@Valid @RequestBody CreatePaymentRequest request) {
		PaymentService.CreationResult result = paymentService.create(idempotencyKey, request);
		boolean replayed = result.outcome() == PaymentService.CreationOutcome.REPLAYED;
		return ResponseEntity.status(replayed ? HttpStatus.OK : HttpStatus.CREATED)
			.location(paymentLocationUri(result.payment().id()))
			.header(IDEMPOTENT_REPLAYED_HEADER, Boolean.toString(replayed))
			.header(IDEMPOTENCY_OUTCOME_HEADER, result.outcome().name())
			.body(result.payment());
	}

	@PostMapping("/{paymentId}/authorize")
	@Operation(summary = "Authorize a payment")
	public ResponseEntity<PaymentResponse> authorize(@PathVariable UUID paymentId) {
		return transition(paymentId, PaymentAction.AUTHORIZE);
	}

	@PostMapping("/{paymentId}/capture")
	@Operation(summary = "Capture a payment")
	public ResponseEntity<PaymentResponse> capture(@PathVariable UUID paymentId) {
		return transition(paymentId, PaymentAction.CAPTURE);
	}

	@PostMapping("/{paymentId}/refund")
	@Operation(summary = "Refund a payment")
	public ResponseEntity<PaymentResponse> refund(@PathVariable UUID paymentId) {
		return transition(paymentId, PaymentAction.REFUND);
	}

	@PostMapping("/{paymentId}/cancel")
	@Operation(summary = "Cancel a payment")
	public ResponseEntity<PaymentResponse> cancel(@PathVariable UUID paymentId) {
		return transition(paymentId, PaymentAction.CANCEL);
	}

	@PostMapping("/{paymentId}/fail")
	@Operation(summary = "Fail a payment")
	public ResponseEntity<PaymentResponse> fail(@PathVariable UUID paymentId) {
		return transition(paymentId, PaymentAction.FAIL);
	}

	@GetMapping("/{paymentId}")
	@Operation(summary = "Get a payment by id")
	public PaymentResponse get(@PathVariable UUID paymentId) {
		return paymentService.get(paymentId);
	}

	@GetMapping
	@Operation(summary = "List payments")
	public PageResponse<PaymentResponse> list(
			@ParameterObject @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
		return PageResponse.from(paymentService.list(pageable));
	}

	@GetMapping("/{paymentId}/audit")
	@Operation(summary = "Get the audit trail for a payment")
	public List<PaymentResponse.Audit> audit(@PathVariable UUID paymentId) {
		return paymentService.getAuditTrail(paymentId);
	}

	private ResponseEntity<PaymentResponse> transition(UUID paymentId, PaymentAction action) {
		PaymentService.TransitionResult result = paymentService.transition(paymentId, action);
		boolean replayed = result.outcome() == Payment.TransitionOutcome.REPLAYED;
		return ResponseEntity.ok()
			.header(IDEMPOTENT_REPLAYED_HEADER, Boolean.toString(replayed))
			.header(TRANSITION_OUTCOME_HEADER, result.outcome().name())
			.body(result.payment());
	}

	private static URI paymentLocationUri(UUID paymentId) {
		return ServletUriComponentsBuilder.fromCurrentRequest()
			.path("/{paymentId}")
			.buildAndExpand(paymentId)
			.toUri();
	}

	@ExceptionHandler(PaymentService.NotFoundException.class)
	ProblemDetail handlePaymentNotFound(PaymentService.NotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment not found",
				ex.getMessage(), request);
	}

	@ExceptionHandler(PaymentService.IdempotencyConflictException.class)
	ProblemDetail handleIdempotencyConflict(PaymentService.IdempotencyConflictException ex,
			HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused",
				ex.getMessage(), request);
	}

	@ExceptionHandler(Payment.StateException.class)
	ProblemDetail handlePaymentState(Payment.StateException ex, HttpServletRequest request) {
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
				"Invalid payment state transition", ex.getMessage(), request);
		problem.setProperty("currentStatus", ex.getCurrentStatus());
		problem.setProperty("action", ex.getAction());
		problem.setProperty("targetStatus", ex.getTargetStatus());
		return problem;
	}

	@ExceptionHandler(PaymentRequestNormalizer.InvalidRequestException.class)
	ProblemDetail handleInvalidPaymentRequest(PaymentRequestNormalizer.InvalidRequestException ex,
			HttpServletRequest request) {
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_REQUEST",
				"Invalid payment request", ex.getMessage(), request);
		if (ex.getField() != null) {
			problem.setProperty("field", ex.getField());
		}
		return problem;
	}

}
