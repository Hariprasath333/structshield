-- Rolling window update for one merchant/payer pair, in a single round trip.
-- KEYS[1] = window:{merchant}:{payer}
-- ARGV[1] = event score (occurredAt, epoch millis)
-- ARGV[2] = event JSON (identical events give identical members, so redelivery is stored once)
-- ARGV[3] = window start (epoch millis); entries scored at or before it are expired
-- ARGV[4] = key TTL in milliseconds
-- Returns the members scored in [window start, event score], ordered by score.
redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[3])
redis.call('PEXPIRE', KEYS[1], ARGV[4])
return redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[3], ARGV[1])
