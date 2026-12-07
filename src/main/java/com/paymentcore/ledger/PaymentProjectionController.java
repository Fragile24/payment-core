package com.paymentcore.ledger;

import com.paymentcore.common.api.ApiExceptionHandler;
import com.paymentcore.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/payment-projections")
@Tag(name = "Payment Projections", description = "Query the eventually consistent payment read model")
public class PaymentProjectionController {

	private final PaymentProjectionQueryService queryService;

	public PaymentProjectionController(PaymentProjectionQueryService queryService) {
		this.queryService = queryService;
	}

	@GetMapping("/{paymentId}")
	@Operation(summary = "Get a payment projection by payment id")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Payment projection found"),
			@ApiResponse(responseCode = "404", description = "Payment projection not found") })
	public PaymentProjectionStore.View get(@PathVariable UUID paymentId) {
		return queryService.get(paymentId);
	}

	@GetMapping
	@Operation(summary = "Search payment projections")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "Matching payment projections"),
			@ApiResponse(responseCode = "400", description = "Invalid filter or pagination parameter") })
	public PageResponse<PaymentProjectionStore.View> search(@RequestParam(required = false) String status,
			@RequestParam(required = false) String currency, @RequestParam(required = false) BigDecimal minAmount,
			@RequestParam(required = false) BigDecimal maxAmount,
			@RequestParam(required = false) Instant updatedAfter,
			@RequestParam(required = false) Instant updatedBefore, @RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return queryService.search(
				new PaymentProjectionFilter(status, currency, minAmount, maxAmount, updatedAfter, updatedBefore), page,
				size);
	}

	@ExceptionHandler(PaymentProjectionQueryService.NotFoundException.class)
	ProblemDetail handleNotFound(PaymentProjectionQueryService.NotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "PAYMENT_PROJECTION_NOT_FOUND",
				"Payment projection not found", ex.getMessage(), request);
	}

}
