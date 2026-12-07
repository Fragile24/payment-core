package com.paymentcore.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "idempotency_keys")
public class IdempotencyRecord {

	public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

	public static final int SHA_256_HEX_LENGTH = 64;

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "idempotency_key", nullable = false, unique = true, length = MAX_IDEMPOTENCY_KEY_LENGTH)
	private String idempotencyKey;

	@Column(name = "request_hash", nullable = false, length = SHA_256_HEX_LENGTH)
	private String requestHash;

	@Column(name = "payment_id", nullable = false)
	private UUID paymentId;

	@Column(name = "response_body", nullable = false, columnDefinition = "text")
	private String responseBody;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected IdempotencyRecord() {
	}

	public static IdempotencyRecord completed(String idempotencyKey, String requestHash, UUID paymentId,
			String responseBody) {
		IdempotencyRecord record = new IdempotencyRecord();
		record.idempotencyKey = idempotencyKey;
		record.requestHash = requestHash;
		record.paymentId = paymentId;
		record.responseBody = responseBody;
		record.createdAt = Instant.now();
		return record;
	}

	public boolean matches(String candidateRequestHash) {
		return this.requestHash.equals(candidateRequestHash);
	}

	public UUID getId() {
		return id;
	}

	public String getIdempotencyKey() {
		return idempotencyKey;
	}

	public String getRequestHash() {
		return requestHash;
	}

	public UUID getPaymentId() {
		return paymentId;
	}

	public String getResponseBody() {
		return responseBody;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

}
