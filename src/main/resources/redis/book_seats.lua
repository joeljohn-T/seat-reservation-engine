-- Makes a confirmed hold's seat keys permanent, so the Redis gate keeps rejecting requests for
-- booked seats instead of letting them through to Postgres once the hold TTL runs out.
--
-- KEYS    seat keys
-- ARGV[1] hold id
--
-- For each key:
--   value is this hold id -> remove the TTL (PERSIST)
--   key is missing        -> set it to this hold id without a TTL (it expired while payment
--                            was in flight, or Redis lost it)
--   any other value       -> leave it alone (it is not ours to change)
--
-- Returns how many keys now belong to this hold without a TTL. Cancelling the booking deletes
-- them with release_seats.lua (compare-and-delete on the same hold id).
local kept = 0
for _, key in ipairs(KEYS) do
    local owner = redis.call('GET', key)
    if owner == ARGV[1] then
        redis.call('PERSIST', key)
        kept = kept + 1
    elseif not owner then
        redis.call('SET', key, ARGV[1])
        kept = kept + 1
    end
end
return kept
