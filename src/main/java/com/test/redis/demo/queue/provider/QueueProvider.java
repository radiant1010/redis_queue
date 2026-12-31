package com.test.redis.demo.queue.provider;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.test.redis.demo.queue.handler.JobProcessingException.Code;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.operations.QueuePolicy;
import com.test.redis.demo.queue.payload.JobPayload;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ListOperations.MoveFrom;
import org.springframework.data.redis.core.ListOperations.MoveTo;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.util.*;

@Service
@RequiredArgsConstructor
public class QueueProvider {
    public static final String INDEX = "queue:jobs";
    public static final String RETENTION = "queue:retention";
    public static final String COUNTERS = "queue:counters";
    private static final DefaultRedisScript<Long> WORKFLOW = workflowScript();
    private static DefaultRedisScript<Long> workflowScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("queue/workflow.lua"));
        script.setResultType(Long.class);
        return script;
    }
    // PEXPIRE에 0을 주면 키가 삭제되므로 단일 스크립트로 Lease 연장과 반납을 함께 처리한다.
    private static final RedisScript<Long> EXPIRE_OWN_LEASE = RedisScript.of(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) end return 0", Long.class);
    private final String owner = UUID.randomUUID().toString();
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final QueuePolicy policy;

    public static String metadataKey(String id) { return "queue:job:" + id; }
    public static String dataKey(QueueType queue, String id) { return queue.getStagingKey() + ":" + id; }

    /** 큐별로 한 번에 하나의 인스턴스만 소비하도록 Lease를 확보한다. */
    public boolean acquireLease(QueueType queue) {
        return renewLease(queue) || Boolean.TRUE.equals(
                redisTemplate.opsForValue().setIfAbsent(queue.getLeaseKey(), owner, policy.getLeaseTtl()));
    }

    public boolean renewLease(QueueType queue) { return expireLease(queue, policy.getLeaseTtl()); }

    public long leaseRenewalMillis() { return policy.getLeaseTtl().toMillis() / 3; }

    public void releaseLease(QueueType queue) { expireLease(queue, Duration.ZERO); }

    private boolean expireLease(QueueType queue, Duration ttl) {
        return Long.valueOf(1).equals(redisTemplate.execute(EXPIRE_OWN_LEASE, List.of(queue.getLeaseKey()),
                owner, Long.toString(ttl.toMillis())));
    }

    public void stageAndEnqueue(String stagingKey, String pendingKey, JobPayload job, Object data) {
        QueueType queue = job.jobType().getQueueType();
        if (!stagingKey.equals(queue.getStagingKey()) || !pendingKey.equals(queue.getPendingKey())) {
            throw new IllegalArgumentException("Queue keys do not match job type");
        }
        requireSuccess(transition("REGISTER", job, toJson(data), "", System.currentTimeMillis()));
    }

    // 외부 데이터 소스를 사용하는 Handler용 Staging 없는 등록 메서드
    public void enqueue(String queueName, JobPayload job) {
        if (!queueName.equals(job.jobType().getQueueType().getPendingKey())) {
            throw new IllegalArgumentException("Unknown pending queue");
        }
        requireSuccess(transition("REGISTER", job, "", "", System.currentTimeMillis()));
    }

    public Optional<JobPayload> dequeueAndMoveToProcessing(String pendingKey, String processingKey, Duration timeout) {
        MoveFrom<String> from = MoveFrom.fromTail(pendingKey);
        MoveTo<String> to = MoveTo.toHead(processingKey);
        // blocking 명령(BLMOVE)은 호출마다 전용 연결을 열므로 대기 작업이 없을 때만 사용한다.
        String json = redisTemplate.opsForList().move(from, to);
        if (json == null) json = redisTemplate.opsForList().move(from, to, timeout);
        if (json == null) return Optional.empty();
        JobPayload job = fromJson(json);
        QueueType queue = job.jobType().getQueueType();
        if (!queue.getPendingKey().equals(pendingKey) || !queue.getProcessingKey().equals(processingKey)) {
            throw new IllegalStateException("Payload belongs to another queue");
        }
        requireClaim(transition("START", job, "", "", System.currentTimeMillis()));
        return Optional.of(job);
    }

    public void removeProcessingQueue(String processingKey, JobPayload job) {
        requireClaim(transition("SUCCESS", job, "", "", System.currentTimeMillis()));
    }

    public void moveToDlq(String processingKey, String dlqKey, JobPayload job) {
        fail(job, Code.HANDLER_RETURNED_FALSE.name(), Code.HANDLER_RETURNED_FALSE.isRetryable());
    }

    public void fail(JobPayload job, String reason, boolean retryable) {
        requireClaim(transition("FAIL", job, "", reason, retryable, System.currentTimeMillis()));
    }

    public void recover(QueueType queue) {
        List<String> entries = redisTemplate.opsForList().range(queue.getProcessingKey(), 0, -1);
        if (entries == null) return;
        // 모든 항목을 먼저 검증해 손상된 데이터가 조용히 삭제되지 않도록 한다.
        List<JobPayload> jobs = entries.stream().map(this::fromJson).toList();
        for (JobPayload job : jobs) {
            if (job.jobType().getQueueType() != queue || metadata(job.jobId()).isEmpty()) {
                throw new IllegalStateException("Cannot recover untracked job " + job.jobId());
            }
        }
        for (JobPayload job : jobs) {
            requireSuccess(transition("RECOVER", job, "", "", System.currentTimeMillis()));
        }
    }

    public void retry(String id) {
        requireSuccess(transition("RETRY", findJob(id), "", "", System.currentTimeMillis()));
    }

    public void cleanup(long now) {
        Set<String> due = redisTemplate.opsForZSet().rangeByScore(RETENTION, 0, now, 0, 100);
        if (due != null) for (String id : due) transition("CLEANUP", findJob(id), "", "", now);
    }

    public Map<String, String> metadata(String id) {
        return redisTemplate.<String, String>opsForHash().entries(metadataKey(id));
    }

    public List<Map<String, String>> jobs(long offset, long limit) {
        Set<String> ids = redisTemplate.opsForZSet().reverseRange(INDEX, offset, offset + limit - 1);
        return ids == null ? List.of() : ids.stream().map(this::metadata).toList();
    }

    public List<Map<String, String>> dlq(QueueType queue, long offset, long limit) {
        List<String> entries = redisTemplate.opsForList().range(queue.getDlqKey(), offset, offset + limit - 1);
        return entries == null ? List.of() : entries.stream().map(this::fromJson)
                .map(job -> metadata(job.jobId())).toList();
    }

    public Map<String, String> counters() {
        return redisTemplate.<String, String>opsForHash().entries(COUNTERS);
    }

    public long expiringCount(long now, long warningMillis) {
        Set<String> ids = redisTemplate.opsForZSet().rangeByScore(RETENTION, 0, now + warningMillis, 0, 100);
        return ids == null ? 0 : ids.stream().map(this::metadata)
                .filter(meta -> "DLQ".equals(meta.get("status"))).count();
    }

    public long oldestAgeMillis(String queueKey, long now) {
        String raw = redisTemplate.opsForList().index(queueKey, -1);
        if (raw == null) return 0;
        Map<String, String> meta = metadata(fromJson(raw).jobId());
        return Math.max(0, now - Long.parseLong(meta.getOrDefault("updatedAt", Long.toString(now))));
    }

    public long getQueueSize(String queueName) {
        Long size = redisTemplate.opsForList().size(queueName);
        return size == null ? 0 : size;
    }

    private JobPayload findJob(String id) {
        Map<String, String> meta = metadata(id);
        if (meta.isEmpty()) throw new NoSuchElementException("Job not found");
        return new JobPayload(JobType.valueOf(meta.get("jobType")), id);
    }

    private Long transition(String operation, JobPayload job, String data, String reason, long now) {
        return transition(operation, job, data, reason, true, now);
    }

    private Long transition(String operation, JobPayload job, String data, String reason, boolean retryable, long now) {
        QueueType q = job.jobType().getQueueType();
        return redisTemplate.execute(WORKFLOW, List.of(dataKey(q, job.jobId()), metadataKey(job.jobId()),
                q.getPendingKey(), q.getProcessingKey(), q.getDlqKey(), INDEX, RETENTION, COUNTERS, q.getLeaseKey()),
                operation, toJson(job), Long.toString(now), data, reason,
                Long.toString(policy.getDlqRetention().toMillis()),
                Long.toString(policy.getMetadataRetention().toMillis()), Integer.toString(policy.getMaxAttempts()), owner,
                Boolean.toString(retryable));
    }

    // 소유권을 잃은 경우 Consumer를 멈추지 않고 Lease와 Processing 상태를 다시 확인한다.
    private void requireClaim(Long result) {
        if (result != null && result == -1) throw new ClaimLostException();
        requireSuccess(result);
    }

    private void requireSuccess(Long result) {
        if (result != null && result == -5) throw new ClaimLostException();
        if (result == null || result != 1) throw new IllegalStateException(switch (result == null ? 0 : result.intValue()) {
            case -2 -> "Job data retention deadline has passed";
            case -3 -> "Maximum attempts reached";
            case -4 -> "Staging data is missing";
            case -6 -> "Permanent failure cannot be retried; fix the cause and submit a new job";
            default -> "Job state conflict or duplicate job ID";
        });
    }

    private JobPayload fromJson(String json) {
        try {
            JobPayload job = objectMapper.readValue(json, JobPayload.class);
            if (job == null) throw new IllegalArgumentException("Null job payload");
            return job;
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid job payload; original preserved in Redis", e);
        }
    }

    private String toJson(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (JacksonException e) { throw new IllegalArgumentException("Cannot serialize queue data", e); }
    }
}
