package com.test.redis.demo.config.queue;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.payload.JobPayload;
import com.test.redis.demo.queue.provider.QueueProvider;
import com.test.redis.demo.util.SystemUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@RequiredArgsConstructor
public class StagingManageService<T> {
    private final SystemUtil systemUtil;
    private final QueueProvider queueProvider;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final QueueType queueType;
    private final JobType jobType;
    private final TypeReference<List<T>> listTypeReference;

    public String processAndEnqueue(List<T> data) {
        return register(systemUtil.generatedUuid(), data);
    }

    /**
     * The same key with the same data returns the first job while its metadata is retained.
     * The data is part of the job ID, so reusing a key by mistake never drops different data.
     */
    public String processAndEnqueue(List<T> data, String idempotencyKey) {
        if (idempotencyKey == null) return processAndEnqueue(data);
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
            throw new IllegalArgumentException("Idempotency-Key must be 1..200 characters");
        }
        String jobId = UUID.nameUUIDFromBytes((idempotencyKey + "\n" + objectMapper.writeValueAsString(data))
                .getBytes(StandardCharsets.UTF_8)).toString();
        try {
            return register(jobId, data);
        } catch (IllegalStateException duplicate) {
            if (queueProvider.metadata(jobId).isEmpty()) throw duplicate;
            return jobId;
        }
    }

    private String register(String jobId, List<T> data) {
        if (data == null || data.isEmpty() || data.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Job data must not be empty or contain null items");
        }
        queueProvider.stageAndEnqueue(queueType.getStagingKey(), queueType.getPendingKey(),
                new JobPayload(jobType, jobId), data);
        return jobId;
    }

    public List<T> getStagedData(String jobId) {
        String json = redisTemplate.opsForValue().get(QueueProvider.dataKey(queueType, jobId));
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readValue(json, listTypeReference);
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid staging data for " + jobId, e);
        }
    }
}
