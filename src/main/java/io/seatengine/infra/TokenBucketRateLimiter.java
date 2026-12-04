package io.seatengine.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Token bucket rate limiter in Redis ({@code redis/token_bucket.lua}).
 *
 * <p>Each bucket holds up to {@code burst} tokens and gains {@code ratePerSecond} tokens per
 * second; a request takes one token or is refused. So a user can send {@code burst} requests at
 * once after being idle, and {@code ratePerSecond} per second after that.
 *
 * <p><b>Why it is safe with many app instances:</b> the bucket lives in Redis, not in each JVM,
 * and the read-refill-take-write runs inside one Lua script, which Redis executes without
 * interleaving any other command. A per-JVM limiter would let each instance grant the full rate.
 *
 * <p><b>If Redis is unavailable, requests are allowed</b> (fail open) and a warning is logged.
 * Rate limiting protects the service from overload; it isn't what keeps seats from being sold
 * twice, so losing it for a while is better than refusing every hold.
 */
@Component
public class TokenBucketRateLimiter {

	private static final Logger log = LoggerFactory.getLogger(TokenBucketRateLimiter.class);

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static final RedisScript<List<Long>> SCRIPT =
			(RedisScript) RedisScript.of(new ClassPathResource("redis/token_bucket.lua"), List.class);

	/** Whether the request may go ahead and, if not, how long until a token is available. */
	public record Decision(boolean allowed, Duration retryAfter) {

		static Decision allow() {
			return new Decision(true, Duration.ZERO);
		}
	}

	private final StringRedisTemplate redis;

	public TokenBucketRateLimiter(StringRedisTemplate redis) {
		this.redis = redis;
	}

	/**
	 * Takes one token from the bucket {@code key}, creating it full if it doesn't exist.
	 *
	 * @param key           Redis key of the bucket, e.g. {@code ratelimit:hold:alice}
	 * @param ratePerSecond tokens added per second
	 * @param burst         bucket size
	 */
	public Decision tryAcquire(String key, double ratePerSecond, int burst) {
		List<Long> result;
		try {
			result = redis.execute(SCRIPT, List.of(key), String.valueOf(ratePerSecond), String.valueOf(burst));
		} catch (DataAccessException e) {
			log.warn("Redis unavailable, not rate limiting {}: {}", key, e.getMessage());
			return Decision.allow();
		}
		if (result == null || result.size() != 2) {
			log.warn("Unexpected rate limiter reply for {}: {}", key, result);
			return Decision.allow();
		}
		return result.get(0) == 1
				? Decision.allow()
				: new Decision(false, Duration.ofMillis(result.get(1)));
	}
}
