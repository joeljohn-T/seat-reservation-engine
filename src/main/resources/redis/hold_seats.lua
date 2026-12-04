-- Atomically claims a group of seats in Redis, all or nothing.
--
-- KEYS    seat keys, e.g. seat:{eventId}:A-12 (all with the same {eventId} hash tag)
-- ARGV[1] hold id, stored as each key's value so the rollback can check ownership
-- ARGV[2] time to live in milliseconds (the hold TTL)
--
-- Returns an empty array on success, or the 1-based positions in KEYS of the seats that are
-- already taken (and then nothing was written).
--
-- Atomic because Redis runs a script start to finish without running any other command in
-- between, so no other request can claim a seat after the check and before the SET.
local taken = {}
for i, key in ipairs(KEYS) do
    if redis.call('EXISTS', key) == 1 then
        taken[#taken + 1] = i
    end
end
if #taken > 0 then
    return taken
end
for _, key in ipairs(KEYS) do
    redis.call('SET', key, ARGV[1], 'PX', ARGV[2])
end
return {}
