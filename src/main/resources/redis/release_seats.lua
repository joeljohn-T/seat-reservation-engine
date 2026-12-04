-- Compare-and-delete: removes each seat key only if it still belongs to this hold.
--
-- KEYS    seat keys
-- ARGV[1] hold id
--
-- Returns how many keys were deleted. A key that expired and was claimed by another hold in
-- the meantime has a different value and is left alone, so a late rollback can never free a
-- seat someone else now holds.
local deleted = 0
for _, key in ipairs(KEYS) do
    if redis.call('GET', key) == ARGV[1] then
        redis.call('DEL', key)
        deleted = deleted + 1
    end
end
return deleted
