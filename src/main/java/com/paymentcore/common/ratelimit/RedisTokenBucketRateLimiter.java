package com.paymentcore.common.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/**
 * Atomic token-bucket rate limiter backed by a Redis Lua script.
 */
public class RedisTokenBucketRateLimiter {

	private static final Logger log = LoggerFactory.getLogger(RedisTokenBucketRateLimiter.class);

	private static final String TOKEN_BUCKET_LUA = """
			local key = KEYS[1]
			local capacity = tonumber(ARGV[1])
			local refill_tokens = tonumber(ARGV[2])
			local refill_period_ms = tonumber(ARGV[3])

			local now = redis.call('TIME')
			local now_ms = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)

			local bucket = redis.call('HMGET', key, 'tokens', 'ts')
			local tokens = tonumber(bucket[1])
			local last_ts = tonumber(bucket[2])

			if tokens == nil or last_ts == nil then
			  tokens = capacity
			  last_ts = now_ms
			else
			  local elapsed = math.max(0, now_ms - last_ts)
			  local refilled = (elapsed * refill_tokens) / refill_period_ms
			  tokens = math.min(capacity, tokens + refilled)
			end

			local allowed = 0
			local retry_after_ms = 0
			if tokens >= 1 then
			  tokens = tokens - 1
			  allowed = 1
			else
			  local deficit = 1 - tokens
			  retry_after_ms = math.ceil((deficit * refill_period_ms) / refill_tokens)
			end

			local ttl_ms = math.max(refill_period_ms * 2, math.ceil((capacity * refill_period_ms) / refill_tokens) * 2)
			redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now_ms))
			redis.call('PEXPIRE', key, ttl_ms)

			return { allowed, math.floor(tokens), retry_after_ms }
			""";

	private final StringRedisTemplate redis;

	private final RateLimitProperties properties;

	private final MeterRegistry meterRegistry;

	private final DefaultRedisScript<List> script;

	public RedisTokenBucketRateLimiter(StringRedisTemplate redis, RateLimitProperties properties,
			MeterRegistry meterRegistry) {
		this.redis = redis;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
		this.script = new DefaultRedisScript<>(TOKEN_BUCKET_LUA, List.class);
	}

	public Decision tryConsume(String clientKey) {
		String redisKey = properties.keyPrefix() + clientKey;
		try {
			List<?> raw = redis.execute(script, List.of(redisKey), String.valueOf(properties.capacity()),
					String.valueOf(properties.refillTokens()), String.valueOf(properties.refillPeriod().toMillis()));
			if (raw == null || raw.size() < 3) {
				return handleBackendFailure(new IllegalStateException("Unexpected empty rate-limit script result"));
			}
			long allowed = asLong(raw.get(0));
			long remaining = asLong(raw.get(1));
			long retryAfterMs = asLong(raw.get(2));
			Decision decision = allowed == 1L ? Decision.allowed(properties.capacity(), remaining)
					: Decision.rejected(properties.capacity(), Math.max(1L, (retryAfterMs + 999L) / 1000L));
			meterRegistry.counter("rate.limit.requests", "outcome", decision.outcome().metricTag()).increment();
			return decision;
		}
		catch (RuntimeException ex) {
			return handleBackendFailure(ex);
		}
	}

	private Decision handleBackendFailure(RuntimeException ex) {
		Decision decision = properties.failureMode() == RateLimitProperties.FailureMode.FAIL_CLOSED
				? Decision.failClosed(properties.capacity()) : Decision.failOpen(properties.capacity());
		meterRegistry.counter("rate.limit.requests", "outcome", decision.outcome().metricTag()).increment();
		log.warn("Redis rate limiter failure mode={} outcome={}: {}", properties.failureMode(), decision.outcome(),
				ex.getMessage());
		return decision;
	}

	private static long asLong(Object value) {
		return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
	}

	public enum Outcome {

		ALLOWED("allowed"), REJECTED("rejected"), FAIL_OPEN("fail_open"), FAIL_CLOSED("fail_closed");

		private final String metricTag;

		Outcome(String metricTag) {
			this.metricTag = metricTag;
		}

		public String metricTag() {
			return metricTag;
		}

		public boolean permitsRequest() {
			return this == ALLOWED || this == FAIL_OPEN;
		}

	}

	public record Decision(Outcome outcome, long limit, long remaining, long retryAfterSeconds) {

		public static Decision allowed(long limit, long remaining) {
			return new Decision(Outcome.ALLOWED, limit, remaining, 0);
		}

		public static Decision rejected(long limit, long retryAfterSeconds) {
			return new Decision(Outcome.REJECTED, limit, 0, Math.max(1, retryAfterSeconds));
		}

		public static Decision failOpen(long limit) {
			return new Decision(Outcome.FAIL_OPEN, limit, 0, 0);
		}

		public static Decision failClosed(long limit) {
			return new Decision(Outcome.FAIL_CLOSED, limit, 0, 0);
		}

	}

}
