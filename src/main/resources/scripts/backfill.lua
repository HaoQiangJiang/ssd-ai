-- backfill.lua: post-commit backfill of the DONE placeholder (design.md D4, tasks 4.1).
-- GET -> compare ownerToken -> SET DONE, atomically, so a late backfill cannot
-- overwrite a placeholder another holder just acquired.
--
-- KEYS[1] = idem:{userId}:{key}
-- ARGV[1] = expected ownerToken (16-byte hex of the acquiring request)
-- ARGV[2] = DONE JSON {"status":"DONE","applicationNo":"...","fingerprint":"...","createdAt":"..."}
-- ARGV[3] = TTL seconds (placeholder and DONE share the same TTL, D8)
--
-- Returns:
--   "OK"       - ownerToken matched; DONE written with EX ttl
--   "NOOP"     - current value is DONE (no ownerToken): already backfilled, skip without write
--   "MISMATCH" - current value is IN_PROGRESS with a different ownerToken: skip without write
--   "ABSENT"   - key gone (evicted / TTL expired): skip without write; reconciliation or
--                the DB uk_user_idem branch covers correctness (D4/D8)

local value = redis.call('GET', KEYS[1])
if not value then
  return 'ABSENT'
end

local owner = string.match(value, '"ownerToken"%s*:%s*"([0-9a-f]+)"')
if not owner then
  -- DONE state (no ownerToken): a late release/backfill must not touch it
  return 'NOOP'
end

if owner ~= ARGV[1] then
  return 'MISMATCH'
end

redis.call('SET', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3]))
return 'OK'
