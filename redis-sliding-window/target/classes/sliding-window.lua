#!lua name=rate_limiter
redis.register_function('sliding_window', function(keys, args)
local now = redis.call('TIME')
local ms = now[1] * 1000 + math.floor(now[2] / 1000)
local window = tonumber(args[1])
local limit = tonumber(args[2])
local bucket = math.floor(ms / window)
local current = keys[1] .. ':' .. bucket
local previous = keys[1] .. ':' .. (bucket - 1)
local count = tonumber(redis.call('GET', current) or '0')
local old = tonumber(redis.call('GET', previous) or '0')
local weight = 1 - (ms % window) / window
local estimate = count + old * weight
if estimate + 1 > limit then
    return {0, count, old, math.floor(weight * 1000)}
end
count = redis.call('INCR', current)
if count == 1 then
    redis.call('PEXPIRE', current, window * 2)
end
return {1, count, old, math.floor(weight * 1000)}
end)
