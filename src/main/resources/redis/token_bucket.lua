-- Token bucket rate limiter: takes one token from the bucket, if there is one.
--
-- KEYS[1] the bucket, e.g. ratelimit:hold:alice. A hash with fields "tokens" and "ts".
-- ARGV[1] refill rate in tokens per second (may be fractional)
-- ARGV[2] bucket size (the largest burst)
--
-- Returns {allowed, retryAfterMs}: allowed is 1 or 0; retryAfterMs is how long until the next
-- token, or 0 when allowed.
--
-- The bucket is refilled lazily: instead of a timer adding tokens, each call adds
-- (time since last call) x rate, capped at the bucket size. The time is Redis' own clock
-- (TIME), so every app instance uses the same clock.
--
-- Atomic because Redis runs the whole script without running any other command in between:
-- two requests can't both read "1 token left" and both take it.
local rate = tonumber(ARGV[1])
local size = tonumber(ARGV[2])

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(bucket[1]) or size
local last = tonumber(bucket[2]) or now

tokens = math.min(size, tokens + math.max(0, now - last) * rate / 1000)

local allowed = 0
local retry_after = 0
if tokens >= 1 then
    tokens = tokens - 1
    allowed = 1
else
    retry_after = math.ceil((1 - tokens) * 1000 / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
-- An idle bucket refills completely after size / rate seconds; after that it's the same as a
-- missing key, so let Redis delete it rather than keep one hash per user forever.
redis.call('PEXPIRE', KEYS[1], math.ceil(size * 1000 / rate) + 1000)

return {allowed, retry_after}
