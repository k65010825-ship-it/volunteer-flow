if redis.replicate_commands then
  redis.replicate_commands()
end

local capacity = tonumber(ARGV[1])
local refill_rate_per_ms = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])
local ttl_ms = tonumber(ARGV[4])

local now = redis.call('TIME')
local now_ms = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)

local data = redis.call('HMGET', KEYS[1], 'tokens', 'last_refill_ms')
local tokens = tonumber(data[1])
local last_refill_ms = tonumber(data[2])

if tokens == nil or last_refill_ms == nil then
  tokens = capacity
  last_refill_ms = now_ms
else
  local elapsed = math.max(0, now_ms - last_refill_ms)
  tokens = math.min(capacity, tokens + elapsed * refill_rate_per_ms)
  last_refill_ms = now_ms
end

if tokens >= requested then
  tokens = tokens - requested
  redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))
  redis.call('PEXPIRE', KEYS[1], ttl_ms)
  return {1, 0, math.floor(tokens)}
end

local deficit = requested - tokens
local retry_after_ms = math.ceil(deficit / refill_rate_per_ms)
if retry_after_ms < 1 then
  retry_after_ms = 1
end
-- Zero write amplification on rejected requests: do not HSET or PEXPIRE when denying traffic.
return {0, retry_after_ms, math.floor(tokens)}
