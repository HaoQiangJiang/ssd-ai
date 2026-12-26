-- read.lua: atomic single-key GET of an idempotency placeholder (design.md D4, tasks 4.1).
-- Prevents read-then-decide races: the value is fetched in the same round-trip that
-- inspects it, so a concurrent backfill cannot interleave between GET and evaluation.
--
-- KEYS[1] = idem:{userId}:{key}
--
-- Returns a single bulk string:
--   "ABSENT"  - no placeholder for the key
--   "OK:<json>" - placeholder present; <json> is the raw placeholder JSON
--                 (IN_PROGRESS: status/ownerToken/fingerprint/createdAt,
--                  DONE: status/applicationNo/fingerprint/createdAt — no ownerToken)

local value = redis.call('GET', KEYS[1])
if not value then
  return 'ABSENT'
end
return 'OK:' .. value
