-- release.lua: release of an IN_PROGRESS placeholder (design.md D4, tasks 4.1).
-- GET -> compare ownerToken -> DEL, atomically, so a late release cannot delete
-- a placeholder another holder just acquired (nor an already-backfilled DONE).
--
-- KEYS[1] = idem:{userId}:{key}
-- ARGV[1] = expected ownerToken (16-byte hex of the releasing request)
--
-- Returns:
--   "OK"       - ownerToken matched; placeholder deleted
--   "NOOP"     - current value is DONE (no ownerToken): skip without delete,
--                protecting the backfilled result from a late release
--   "MISMATCH" - current value is IN_PROGRESS with a different ownerToken: skip without delete
--   "ABSENT"   - key already gone: nothing to delete

local value = redis.call('GET', KEYS[1])
if not value then
  return 'ABSENT'
end

local owner = string.match(value, '"ownerToken"%s*:%s*"([0-9a-f]+)"')
if not owner then
  -- DONE state (no ownerToken): no-op, do not delete the backfilled result
  return 'NOOP'
end

if owner ~= ARGV[1] then
  return 'MISMATCH'
end

redis.call('DEL', KEYS[1])
return 'OK'
