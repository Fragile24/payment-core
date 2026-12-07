package com.paymentcore.payment.service;

import com.paymentcore.payment.dto.PaymentResponse;
import com.paymentcore.payment.service.PaymentRequestNormalizer.Normalized;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

@Component
public class RedisIdempotencyCache {

	private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyCache.class);

	private final StringRedisTemplate redis;

	private final IdempotencyCacheProperties properties;

	private final JsonMapper jsonMapper;

	private final PaymentMetrics metrics;

	public RedisIdempotencyCache(ObjectProvider<StringRedisTemplate> redisProvider, IdempotencyCacheProperties properties,
			JsonMapper jsonMapper, PaymentMetrics metrics) {
		this.redis = redisProvider.getIfAvailable();
		this.properties = properties;
		this.jsonMapper = jsonMapper;
		this.metrics = metrics;
	}

	public Optional<PaymentService.CreationResult> lookup(Normalized request) {
		if (isDisabled()) {
			return Optional.empty();
		}

		Optional<Entry> cachedEntry = readCachedEntry(cacheKey(request));
		if (cachedEntry.isEmpty()) {
			return Optional.empty();
		}

		Entry entry = cachedEntry.get();
		if (!entry.requestHash().equals(request.requestHash())) {
			metrics.recordIdempotencyCache(Outcome.CONFLICT);
			throw new PaymentService.IdempotencyConflictException(request.idempotencyKey());
		}

		return deserializeCachedResponse(entry)
			.map((response) -> new PaymentService.CreationResult(response, PaymentService.CreationOutcome.REPLAYED));
	}

	public void put(Normalized request, PaymentResponse response) {
		if (isDisabled()) {
			return;
		}
		try {
			String responseBody = jsonMapper.writeValueAsString(response);
			String entryJson = jsonMapper.writeValueAsString(new Entry(request.requestHash(), responseBody));
			redis.opsForValue().set(cacheKey(request), entryJson, properties.ttl());
		}
		catch (RuntimeException ex) {
			metrics.recordIdempotencyCache(Outcome.ERROR);
			log.warn("Redis idempotency cache write failed (database commit unaffected): {}", ex.getMessage());
		}
	}

	private Optional<Entry> readCachedEntry(String redisKey) {
		String raw;
		try {
			raw = redis.opsForValue().get(redisKey);
		}
		catch (RuntimeException ex) {
			metrics.recordIdempotencyCache(Outcome.ERROR);
			log.warn("Redis idempotency lookup failed; falling back to database: {}", ex.getMessage());
			return Optional.empty();
		}

		if (raw == null) {
			metrics.recordIdempotencyCache(Outcome.MISS);
			return Optional.empty();
		}

		try {
			return Optional.of(jsonMapper.readValue(raw, Entry.class));
		}
		catch (RuntimeException ex) {
			metrics.recordIdempotencyCache(Outcome.ERROR);
			log.warn("Corrupted idempotency cache entry; falling back to database: {}", ex.getMessage());
			return Optional.empty();
		}
	}

	private Optional<PaymentResponse> deserializeCachedResponse(Entry entry) {
		try {
			PaymentResponse response = jsonMapper.readValue(entry.responseBody(), PaymentResponse.class);
			metrics.recordIdempotencyCache(Outcome.HIT);
			return Optional.of(response);
		}
		catch (RuntimeException ex) {
			metrics.recordIdempotencyCache(Outcome.ERROR);
			log.warn("Could not deserialize cached payment response; falling back to database: {}", ex.getMessage());
			return Optional.empty();
		}
	}

	private boolean isDisabled() {
		return !properties.enabled() || redis == null;
	}

	private String cacheKey(Normalized request) {
		return properties.keyPrefix() + request.idempotencyKey();
	}

	record Entry(String requestHash, String responseBody) {
	}

	public enum Outcome {

		HIT("hit"), MISS("miss"), CONFLICT("conflict"), ERROR("error");

		private final String metricTag;

		Outcome(String metricTag) {
			this.metricTag = metricTag;
		}

		public String metricTag() {
			return metricTag;
		}

	}

}
