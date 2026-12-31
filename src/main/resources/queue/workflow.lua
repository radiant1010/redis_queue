-- 단일 Redis 인스턴스에서 작업 상태 변경(State Transition)을 원자적으로 수행한다.
-- KEYS: data, metadata, pending, processing, dlq, job index, retention index, counters, lease
-- ARGV: operation, payload JSON, now, data JSON(없으면 빈 문자열), error code, data TTL ms,
--       metadata TTL ms, 최대 수동 재처리 횟수, Lease 소유자 ID, 재처리 가능 여부('true' 또는 'false')
local op, payload, now = ARGV[1], ARGV[2], tonumber(ARGV[3])
local job = cjson.decode(payload)
local function check(key, expected)
    local actual = redis.call('TYPE', key).ok
    if actual ~= 'none' and actual ~= expected then
        error('Unexpected Redis key type; expected ' .. expected)
    end
end
check(KEYS[2], 'hash')
check(KEYS[6], 'zset')
check(KEYS[7], 'zset')
check(KEYS[8], 'hash')
local state = redis.call('HGET', KEYS[2], 'status')
local function update(status)
    redis.call('HSET', KEYS[2], 'status', status, 'updatedAt', now)
end
local function member(key, rank)
    if not redis.call('LPOS', key, payload, 'RANK', rank or 1) then error('Job missing from expected queue') end
end
-- Redis Lua는 중간 오류 시 롤백되지 않으므로 쓰기에 필요한 필드를 먼저 검증한다.
local function required(field)
    return redis.call('HGET', KEYS[2], field) or error('Job metadata is missing ' .. field)
end
if op == 'START' or op == 'SUCCESS' or op == 'FAIL' or op == 'RECOVER' then
    check(KEYS[3], 'list')
    check(KEYS[4], 'list')
    -- Lease가 다른 인스턴스로 넘어간 경우 지연된 요청을 차단한다.
    if redis.call('GET', KEYS[9]) ~= ARGV[9] then
        -- Lease를 잃은 직후 꺼낸 작업이 아직 미복구 상태라면 Pending 앞으로 되돌린다.
        if op == 'START' and state == 'PENDING' and redis.call('LPOS', KEYS[4], payload) then
            redis.call('RPUSH', KEYS[3], payload)
            redis.call('LREM', KEYS[4], 1, payload)
        end
        return -5
    end
end
if op == 'REGISTER' then
    check(KEYS[1], 'string')
    check(KEYS[3], 'list')
    if redis.call('EXISTS', KEYS[1]) == 1 or state then return -1 end
    if ARGV[4] ~= '' then redis.call('SET', KEYS[1], ARGV[4]) end
    redis.call('HSET', KEYS[2], 'jobId', job.jobId, 'jobType', job.jobType,
        'status', 'PENDING', 'attempts', 0, 'createdAt', now, 'updatedAt', now)
    redis.call('LPUSH', KEYS[3], payload)
    redis.call('ZADD', KEYS[6], now, job.jobId)
    return 1
elseif op == 'START' then
    if state ~= 'PENDING' or not redis.call('LPOS', KEYS[4], payload) then return -1 end
    local attempt = redis.call('HINCRBY', KEYS[2], 'attempts', 1)
    update('PROCESSING')
    redis.call('HSET', KEYS[2], 'attempt.' .. attempt .. '.startedAt', now)
    return 1
elseif op == 'SUCCESS' then
    if state ~= 'PROCESSING' then return -1 end
    member(KEYS[4])
    local attempt = required('attempts')
    redis.call('LREM', KEYS[4], 1, payload)
    redis.call('DEL', KEYS[1])
    update('SUCCEEDED')
    redis.call('HSET', KEYS[2], 'attempt.' .. attempt .. '.outcome', 'SUCCEEDED',
        'attempt.' .. attempt .. '.finishedAt', now,
        'metadataExpiresAt', now + tonumber(ARGV[7]))
    redis.call('ZADD', KEYS[7], now + tonumber(ARGV[7]), job.jobId)
    redis.call('HINCRBY', KEYS[8], 'succeeded', 1)
    return 1
elseif op == 'FAIL' then
    check(KEYS[5], 'list')
    if state ~= 'PROCESSING' then return -1 end
    member(KEYS[4])
    local attempt = required('attempts')
    redis.call('LPUSH', KEYS[5], payload)
    redis.call('LREM', KEYS[4], 1, payload)
    update('DLQ')
    redis.call('HSET', KEYS[2], 'lastFailure', ARGV[5], 'retryable', ARGV[10], 'failedAt', now,
        'attempt.' .. attempt .. '.outcome', 'FAILED',
        'attempt.' .. attempt .. '.error', ARGV[5],
        'attempt.' .. attempt .. '.finishedAt', now,
        'expiresAt', now + tonumber(ARGV[6]), 'metadataExpiresAt', now + tonumber(ARGV[7]))
    redis.call('ZADD', KEYS[7], now + tonumber(ARGV[6]), job.jobId)
    redis.call('HINCRBY', KEYS[8], 'failed', 1)
    return 1
elseif op == 'RETRY' then
    check(KEYS[1], 'string')
    check(KEYS[3], 'list')
    check(KEYS[5], 'list')
    if state ~= 'DLQ' then return -1 end
    -- 영구 실패만 거부한다. retryable 필드가 없는 이전 작업은 재처리할 수 있다.
    if redis.call('HGET', KEYS[2], 'retryable') == 'false' then return -6 end
    if tonumber(redis.call('HGET', KEYS[2], 'expiresAt')) <= now then return -2 end
    if tonumber(redis.call('HGET', KEYS[2], 'attempts')) >= tonumber(ARGV[8]) then return -3 end
    if redis.call('EXISTS', KEYS[1]) == 0 then return -4 end
    member(KEYS[5])
    redis.call('LPUSH', KEYS[3], payload)
    redis.call('LREM', KEYS[5], 1, payload)
    update('PENDING')
    redis.call('HDEL', KEYS[2], 'expiresAt', 'metadataExpiresAt')
    redis.call('ZREM', KEYS[7], job.jobId)
    return 1
elseif op == 'RECOVER' then
    if state ~= 'PROCESSING' and state ~= 'PENDING' then return -1 end
    member(KEYS[4])
    local attempt = required('attempts')
    -- 중단된 작업을 기존 Pending 대기 작업보다 먼저 실행하도록 꺼내는 쪽 끝에 삽입한다.
    redis.call('RPUSH', KEYS[3], payload)
    redis.call('LREM', KEYS[4], 1, payload)
    if state == 'PROCESSING' then
        redis.call('HSET', KEYS[2], 'attempt.' .. attempt .. '.outcome', 'INTERRUPTED',
            'attempt.' .. attempt .. '.finishedAt', now)
    end
    update('PENDING')
    redis.call('HINCRBY', KEYS[2], 'recoveries', 1)
    return 1
elseif op == 'CLEANUP' then
    check(KEYS[5], 'list')
    if state == 'DLQ' and tonumber(redis.call('HGET', KEYS[2], 'expiresAt')) <= now then
        -- 가장 오래된 실패 항목이 리스트 꼬리에 있으므로 뒤에서부터 탐색해 정리 비용을 줄인다.
        member(KEYS[5], -1)
        local metadataExpiresAt = required('metadataExpiresAt')
        redis.call('DEL', KEYS[1])
        redis.call('LREM', KEYS[5], -1, payload)
        update('EXPIRED')
        redis.call('ZADD', KEYS[7], metadataExpiresAt, job.jobId)
        return 1
    elseif (state == 'EXPIRED' or state == 'SUCCEEDED')
            and tonumber(redis.call('HGET', KEYS[2], 'metadataExpiresAt')) <= now then
        redis.call('DEL', KEYS[2])
        redis.call('ZREM', KEYS[6], job.jobId)
        redis.call('ZREM', KEYS[7], job.jobId)
        return 1
    end
    return 0
end
return redis.error_reply('Unknown operation')
