package io.cloudweave.model;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisNoScriptException;

import java.util.List;

/**
 * Every key for one quota group uses the same Redis hash tag. Redis TIME is authoritative.
 * The RPM and TPM window is (now - 60s, now], attributed to the start of each attempt.
 * The lease lifetime is independent of that window.
 */
final class ProviderPermitScripts {
    private ProviderPermitScripts() {}

    // Redis 5 requires command replication for writes after TIME. Later versions use it by default.
    private static final String CLOCK = """
            redis.replicate_commands()
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            """;

    private static final String LEASE = """
            local function hold(key, id, ttl)
              redis.call('ZADD', key, now + ttl, id)
              -- A shorter lease during a rollout must not evict another owner's longer lease.
              if redis.call('PTTL', key) < ttl then redis.call('PEXPIRE', key, ttl + 1000) end
            end
            local function occupy(id, ttl)
              hold(KEYS[1], id, ttl)
              -- Project membership always participates. Only assessments have the sixth key.
              for i = 5, #KEYS do hold(KEYS[i], id, ttl) end
              local keep = math.max(ttl + 1000, 61000)
              if redis.call('PTTL', KEYS[4]) < keep then redis.call('PEXPIRE', KEYS[4], keep) end
            end
            """;

    // Do not shorten an existing cooldown when two replicas observe different Retry-After values.
    static final Script COOL = new Script("""
            local current = redis.call('PTTL', KEYS[1])
            if current < tonumber(ARGV[1]) then
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[1])
              return 1
            end
            return 0
            """);

    static final Script COOLING = new Script("return tonumber(redis.call('GET', KEYS[1]) or '0') or -1");

    static final Script ACTIVE = new Script(CLOCK + """
            return redis.call('ZCOUNT', KEYS[1], '(' .. now, '+inf')
            """);

    // ZSET by UUID for expiry and start time, HASH by UUID for tokens and their running sum.
    // Prune at most 256 old starts per invocation. Never admit on the basis of an incomplete sum.
    static final Script ACQUIRE = new Script(CLOCK + LEASE + """
            local live, starts, usage = KEYS[1], KEYS[2], KEYS[3]
            local id, ttl, estimate = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3])
            redis.call('ZREMRANGEBYSCORE', live, '-inf', now)
            local capacity = tonumber(ARGV[4])
            local active = redis.call('ZCARD', live)
            -- A stale replica cannot silently multiply the cap. Change limits only when drained.
            local signature = table.concat(ARGV, ':', 4, 8)
            if redis.call('GET', KEYS[4]) ~= signature then
              if active > 0 or redis.call('ZCOUNT', starts, '(' .. (now - 60000), '+inf') > 0 then return 6 end
              redis.call('SET', KEYS[4], signature, 'PX', 61000)
            end
            if active >= capacity then return 1 end

            for i = 5, #KEYS do redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', now) end
            local projectCap = tonumber(ARGV[7])
            if projectCap > 0 and redis.call('ZCARD', KEYS[5]) >= projectCap then return 4 end
            if KEYS[6] and redis.call('ZCARD', KEYS[6]) >= capacity - tonumber(ARGV[8]) then return 5 end

            local old = redis.call('ZRANGEBYSCORE', starts, '-inf', now - 60000, 'LIMIT', 0, 256)
            if #old > 0 then
              local expired = 0
              for _, amount in ipairs(redis.call('HMGET', usage, unpack(old))) do
                expired = expired + tonumber(amount)
              end
              redis.call('HINCRBY', usage, 'total', -expired)
              redis.call('HDEL', usage, unpack(old))
              redis.call('ZREM', starts, unpack(old))
              if #old == 256 then return -1 end
            end
            if redis.call('ZCARD', starts) >= tonumber(ARGV[5]) then return 2 end
            local tokens = tonumber(redis.call('HGET', usage, 'total') or 0)
            if tokens + estimate > tonumber(ARGV[6]) then return 3 end

            occupy(id, ttl)
            redis.call('ZADD', starts, now, id)
            redis.call('HSET', usage, id, estimate)
            redis.call('HINCRBY', usage, 'total', estimate)
            redis.call('PEXPIRE', starts, 61000)
            redis.call('PEXPIRE', usage, 61000)
            return 0
            """);

    static final Script RENEW = new Script(CLOCK + LEASE + """
            local id, ttl = ARGV[1], tonumber(ARGV[2])
            local expiry = tonumber(redis.call('ZSCORE', KEYS[1], id) or 0)
            if expiry <= now or redis.call('EXISTS', KEYS[4]) == 0 then return 0 end
            occupy(id, ttl)
            return 1
            """);

    static final Script RELEASE = new Script(CLOCK + """
            local id, actual = ARGV[1], tonumber(ARGV[2])
            local removed = redis.call('ZREM', KEYS[1], id)
            for i = 5, #KEYS do redis.call('ZREM', KEYS[i], id) end
            -- No receipt means unknown consumption. Keep the estimate, including on timeout.
            local started = tonumber(redis.call('ZSCORE', KEYS[2], id) or 0)
            if actual >= 0 and started > now - 60000 then
              local previous = tonumber(redis.call('HGET', KEYS[3], id))
              redis.call('HINCRBY', KEYS[3], 'total', actual - previous)
              redis.call('HSET', KEYS[3], id, actual)
            end
            return removed
            """);

    /** Cache only the Redis script digest. Retrying an ambiguous write after a timeout is unsafe. */
    static final class Script {
        private final String source;
        private volatile String digest;

        Script(String source) {
            this.source = source;
        }

        long eval(JedisPooled client, List<String> keys, List<String> arguments) {
            if (digest == null) digest = client.scriptLoad(source);
            try {
                return (Long) client.evalsha(digest, keys, arguments);
            } catch (JedisNoScriptException cold) {
                return (Long) client.eval(source, keys, arguments);
            }
        }
    }
}
